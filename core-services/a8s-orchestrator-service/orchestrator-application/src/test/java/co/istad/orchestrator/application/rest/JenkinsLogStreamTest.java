package co.istad.orchestrator.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.service.port.input.TriggerDeploymentPipelineUseCase;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import co.istad.orchestrator.application.service.ProjectCleanupMonitor;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort.JenkinsLogChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class JenkinsLogStreamTest {

    private final JenkinsPipelinePort jenkins = mock(JenkinsPipelinePort.class);
    private final DeploymentPipelineRepositoryPort runs = mock(DeploymentPipelineRepositoryPort.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
    private final Authentication user = new TestingAuthenticationToken("user", "n/a");
    private final MicroservicePipelineController controller = new MicroservicePipelineController(
            mock(TriggerDeploymentPipelineUseCase.class), runs, mock(ProjectCleanupMonitor.class), guard);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "jenkinsPipelinePort", jenkins);
        when(jenkins.findBuildWorkspace("deploy-microservices", 19)).thenReturn(Optional.of("ws-mine"));
        when(guard.canAccessNamespace("ws-mine", user)).thenReturn(true);
    }

    /** Everything sent before a browser is connected, as text. */
    private static String sent(SseEmitter emitter) {
        Collection<?> events = (Collection<?>) ReflectionTestUtils.getField(emitter, "earlySendAttempts");
        return events.stream().map(event -> String.valueOf(((ResponseBodyEmitter.DataWithMediaType) event).getData()))
                .collect(Collectors.joining());
    }

    private static void awaitEnd(SseEmitter emitter) {
        await().atMost(Duration.ofSeconds(15)).until(() ->
                Boolean.TRUE.equals(ReflectionTestUtils.getField(emitter, "complete")));
    }

    @Test
    void aStrangerGetsNothingOfTheBuild() {
        when(jenkins.findBuildWorkspace("deploy-microservices", 8)).thenReturn(Optional.of("ws-theirs"));
        when(jenkins.findBuildWorkspace("deploy-microservices", 9)).thenReturn(Optional.empty());
        // Their own queue number does not help: Jenkins decides which build it became.
        for (int build : new int[]{8, 9}) {
            when(jenkins.fetchProgressiveLogs(any(), any(), any(), anyLong()))
                    .thenReturn(new JenkinsLogChunk(build, "secret line", 11, false, false, "SUCCESS"));
            SseEmitter emitter = controller.streamJenkinsLogs("deploy-microservices", 7, build, null, UUID.randomUUID(), null, user);
            awaitEnd(emitter);
            assertFalse(sent(emitter).contains("secret line"));
            assertFalse(sent(emitter).contains("SUCCESS"));
            assertTrue(sent(emitter).contains("not in one of your workspaces"));
        }
        verifyNoInteractions(runs);
    }

    @Test
    void aJobNameCannotChangeTheJenkinsAddress() {
        awaitEnd(controller.streamJenkinsLogs("../computer", null, 1, null, null, null, user));
        verifyNoInteractions(jenkins);
    }

    @Test
    void silenceFromJenkinsIsNoRefusal() {
        when(jenkins.findBuildWorkspace("deploy-microservices", 19))
                .thenThrow(new IllegalStateException("timeout")).thenReturn(Optional.of("ws-mine"));
        when(jenkins.fetchProgressiveLogs(any(), any(), any(), anyLong()))
                .thenReturn(new JenkinsLogChunk(19, "my line", 7, false, false, "SUCCESS"));

        SseEmitter emitter = controller.streamJenkinsLogs("deploy-microservices", null, 19, null, null, null, user);
        awaitEnd(emitter);

        assertTrue(sent(emitter).contains("my line"));
        assertTrue(sent(emitter).contains("event:complete"));
        verify(jenkins, times(2)).fetchProgressiveLogs("deploy-microservices", null, 19, 0);
    }

    @Test
    void savesOnlyTheRealResult() {
        DeploymentPipelineAggregate run = new DeploymentPipelineAggregate();
        UUID id = UUID.randomUUID();
        when(runs.findById(id)).thenReturn(Optional.of(run));
        List<String> saved = new CopyOnWriteArrayList<>();
        when(runs.save(any())).thenAnswer(call -> {
            saved.add(String.valueOf(run.getStatus()));
            return run;
        });
        when(jenkins.fetchProgressiveLogs(any(), any(), any(), anyLong())).thenReturn(
                new JenkinsLogChunk(19, "", 0, true, false, "ERROR"),
                new JenkinsLogChunk(19, "last line", 9, false, false, null),
                new JenkinsLogChunk(19, "", 9, false, false, "SUCCESS"));

        controller.streamJenkinsLogs("deploy-microservices", 7, null, null, id, null, user);

        verify(runs, timeout(15_000).times(2)).save(any());
        verify(jenkins, times(3)).fetchProgressiveLogs(any(), any(), any(), anyLong());
        assertEquals("SUCCESS", saved.get(1));
        assertEquals(false, saved.contains("FAILED"));
    }
}

package co.istad.orchestrator.application.service;

import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort.JenkinsLogChunk;
import co.istad.orchestrator.service.port.output.PipelineEventPublisherPort;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProjectCleanupMonitorTest {

    private final PipelineEventPublisherPort publisher = mock(PipelineEventPublisherPort.class);
    private final JenkinsPipelinePort jenkins = mock(JenkinsPipelinePort.class);
    private final UUID projectId = UUID.randomUUID();
    private final List<String> ends = new ArrayList<>();

    private void follow(Duration maxWatch, JenkinsLogChunk first, JenkinsLogChunk... next) throws InterruptedException {
        when(jenkins.fetchProgressiveLogs(any(), any(), any(), anyLong())).thenReturn(first, next);
        new ProjectCleanupMonitor(publisher, Duration.ofMillis(5), maxWatch)
                .watch(jenkins,
                        new JenkinsPipelinePort.JenkinsTriggerResult(true, "deploy-microservices", null, 7, "queued"),
                        new ProjectCleanupMonitor.CleanupTarget(projectId, "owner", "shop"), ends::add)
                .join(5_000);
    }

    private static JenkinsLogChunk queued() {
        return new JenkinsLogChunk(null, "", 0, true, true, "Waiting");
    }

    @Test
    void tellsTheOwnerWhyJenkinsFailed() throws Exception {
        follow(Duration.ofSeconds(5), queued(),
                new JenkinsLogChunk(14, "[Pipeline] error\n", 17, true, false, null),
                new JenkinsLogChunk(14, "ERROR: Service 'teardown' missing 'repoUrl'\nFinished: FAILURE\n", 80, false, false, "FAILURE"));

        verify(publisher).publishProjectCleanupFailed(projectId, "owner", "shop",
                "deploy-microservices #14 ended with FAILURE: Service 'teardown' missing 'repoUrl'");
        assertEquals(List.of("deploy-microservices #14 ended with FAILURE: Service 'teardown' missing 'repoUrl'"), ends);
    }

    @Test
    void staysQuietWhenTheCleanupSucceeds() throws Exception {
        follow(Duration.ofSeconds(5), queued(), new JenkinsLogChunk(14, "Finished: SUCCESS\n", 18, false, false, "SUCCESS"));

        verifyNoInteractions(publisher);
        assertEquals(Collections.singletonList(null), ends);
    }

    @Test
    void keepsWatchingWhenJenkinsCannotBeReadForAMoment() throws Exception {
        follow(Duration.ofSeconds(5),
                new JenkinsLogChunk(14, "", 0, false, false, "ERROR"),
                new JenkinsLogChunk(14, "", 0, false, false, null),
                new JenkinsLogChunk(14, "", 0, false, false, "SUCCESS"));

        verifyNoInteractions(publisher);
    }

    @Test
    void saysSoWhenJenkinsNeverReportsAResult() throws Exception {
        follow(Duration.ofMillis(40), queued());

        verify(publisher).publishProjectCleanupFailed(eq(projectId), eq("owner"), eq("shop"), contains("did not report a result"));
    }
}

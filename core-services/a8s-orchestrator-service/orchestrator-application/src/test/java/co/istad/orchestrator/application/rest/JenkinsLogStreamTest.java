package co.istad.orchestrator.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.service.port.input.TriggerDeploymentPipelineUseCase;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import co.istad.orchestrator.application.service.ProjectCleanupMonitor;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort.JenkinsLogChunk;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JenkinsLogStreamTest {

    @Test
    void savesOnlyTheRealResult() {
        JenkinsPipelinePort jenkins = mock(JenkinsPipelinePort.class);
        DeploymentPipelineRepositoryPort runs = mock(DeploymentPipelineRepositoryPort.class);
        var controller = new MicroservicePipelineController(mock(TriggerDeploymentPipelineUseCase.class), runs,
                mock(ProjectCleanupMonitor.class), mock(WorkspaceOwnershipGuard.class));
        ReflectionTestUtils.setField(controller, "jenkinsPipelinePort", jenkins);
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

        controller.streamJenkinsLogs("deploy-microservices", 7, null, null, id, null);

        verify(runs, timeout(15_000).times(2)).save(any());
        verify(jenkins, times(3)).fetchProgressiveLogs(any(), any(), any(), anyLong());
        assertEquals("SUCCESS", saved.get(1));
        assertEquals(false, saved.contains("FAILED"));
    }
}

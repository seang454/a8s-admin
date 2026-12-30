package co.istad.orchestrator.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.application.rest.MicroservicePipelineController.MonolithRollbackRequest;
import co.istad.orchestrator.application.service.ProjectCleanupMonitor;
import co.istad.orchestrator.application.service.ProjectRemovalService;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.domain.enums.PipelineStatus;
import co.istad.orchestrator.service.port.input.TriggerDeploymentPipelineUseCase;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Going back to an earlier version uses the image of that build, also when a rollback had put it online before. */
class MonolithRollbackTest {

    private final UUID projectId = UUID.randomUUID();
    private final UUID clusterId = UUID.randomUUID();
    private final Authentication user = new TestingAuthenticationToken("user", "n/a");
    private final List<DeploymentPipelineAggregate> runs = new ArrayList<>();
    private final TriggerDeploymentPipelineUseCase pipelines = mock(TriggerDeploymentPipelineUseCase.class);
    private final DeploymentPipelineRepositoryPort repository = mock(DeploymentPipelineRepositoryPort.class);
    private final JenkinsPipelinePort jenkins = mock(JenkinsPipelinePort.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
    private final MicroservicePipelineController controller =
            new MicroservicePipelineController(pipelines, repository, mock(ProjectCleanupMonitor.class), mock(ProjectRemovalService.class), guard);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "jenkinsPipelinePort", jenkins);
        when(repository.findAllByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(runs);
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());
        when(guard.canAccessProject(projectId, user)).thenReturn(true);
        when(pipelines.triggerPipeline(any())).thenAnswer(call -> DeploymentPipelineAggregate.triggerPipeline(projectId, clusterId, "x", "main"));
        when(jenkins.triggerMonolithRollback(any())).thenReturn(
                new JenkinsPipelinePort.JenkinsTriggerResult(true, "monolith-deploy-pipeline", null, 7, "queued"));
    }

    /** Adds an older run. */
    private DeploymentPipelineAggregate run(int build, PipelineStatus status, String rollbackTo) {
        DeploymentPipelineAggregate run = DeploymentPipelineAggregate.triggerPipeline(projectId, clusterId, "x", "main");
        run.setBuildNumber(build);
        run.setStatus(status);
        run.setJenkinsJobName("monolith-deploy-pipeline");
        run.setContainerImageTag(rollbackTo);
        runs.add(run);
        return run;
    }

    private ResponseEntity<Map<String, Object>> rollBackTo(UUID pipelineId) {
        return controller.rollbackMonolith(new MonolithRollbackRequest(projectId, pipelineId, "u", "ws", "shop"), user);
    }

    @Test
    void theImageOfTheEarlierBuildGoesOnline() {
        run(30, PipelineStatus.FAILED, null);
        run(29, PipelineStatus.SUCCESS, null);
        DeploymentPipelineAggregate earlier = run(12, PipelineStatus.SUCCESS, null);

        ResponseEntity<Map<String, Object>> response = rollBackTo(earlier.getId());

        assertEquals(202, response.getStatusCode().value());
        assertEquals(12, response.getBody().get("rollbackTo"));
        verify(jenkins).triggerMonolithRollback(new JenkinsPipelinePort.MonolithRollbackRequest(
                "u", "ws", "shop", "main", "cluster-" + clusterId, 12));
        verify(guard).findDeploymentRefusal("ws", "cluster-" + clusterId, user);
        verify(repository).save(argThat(saved -> "12".equals(saved.getContainerImageTag())
                && saved.getQueueItemId() == 7 && saved.getStatus() == PipelineStatus.RUNNING));
    }

    @Test
    void aRollbackCanBeRepeatedLater() {
        run(33, PipelineStatus.SUCCESS, null);
        DeploymentPipelineAggregate rollback = run(31, PipelineStatus.SUCCESS, "12");

        assertEquals(12, rollBackTo(rollback.getId()).getBody().get("rollbackTo"));
    }

    @Test
    void theVersionThatIsOnlineIsNotStartedAgain() {
        DeploymentPipelineAggregate online = run(31, PipelineStatus.SUCCESS, "12");
        DeploymentPipelineAggregate replaced = run(29, PipelineStatus.SUCCESS, null);
        DeploymentPipelineAggregate source = run(12, PipelineStatus.SUCCESS, null);

        assertEquals(409, rollBackTo(online.getId()).getStatusCode().value());
        assertEquals(409, rollBackTo(source.getId()).getStatusCode().value());
        verifyNoInteractions(jenkins);
        assertEquals(202, rollBackTo(replaced.getId()).getStatusCode().value());
    }

    @Test
    void nothingStartsForOtherVersionsOrOtherPeople() {
        run(33, PipelineStatus.SUCCESS, null);
        DeploymentPipelineAggregate failed = run(32, PipelineStatus.FAILED, null);
        DeploymentPipelineAggregate good = run(31, PipelineStatus.SUCCESS, null);
        assertEquals(409, rollBackTo(failed.getId()).getStatusCode().value());
        assertEquals(404, rollBackTo(UUID.randomUUID()).getStatusCode().value());
        assertEquals(404, rollBackTo(null).getStatusCode().value());

        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.of("No access."));
        assertEquals(403, rollBackTo(good.getId()).getStatusCode().value());
        verifyNoInteractions(jenkins, pipelines);
    }

    @Test
    void nothingIsRecordedWhenJenkinsDoesNotStart() {
        run(33, PipelineStatus.SUCCESS, null);
        DeploymentPipelineAggregate good = run(31, PipelineStatus.SUCCESS, null);
        when(jenkins.triggerMonolithRollback(any())).thenThrow(new IllegalStateException("http://jenkins.internal down"));

        ResponseEntity<Map<String, Object>> response = rollBackTo(good.getId());

        assertEquals(503, response.getStatusCode().value());
        assertEquals("The rollback could not be started. Please try again in a few minutes.", response.getBody().get("message"));
        verify(repository, never()).save(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void theHistorySaysWhichRunsWereRollbacks() {
        run(31, PipelineStatus.SUCCESS, "12");
        run(12, PipelineStatus.SUCCESS, null);

        var shown = (List<Map<String, Object>>) controller.getProjectDeployments(projectId, user).getBody().get("runs");
        assertEquals(12, shown.getFirst().get("rollbackTo"));
        assertNull(shown.getLast().get("rollbackTo"));
    }
}

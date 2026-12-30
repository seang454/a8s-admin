package co.istad.orchestrator.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.application.rest.MicroservicePipelineController.MicroservicesDeployRequest;
import co.istad.orchestrator.application.rest.MicroservicePipelineController.MonolithDeployRequest;
import co.istad.orchestrator.application.rest.MicroservicePipelineController.MonolithRollbackRequest;
import co.istad.orchestrator.application.service.ProjectCleanupMonitor;
import co.istad.orchestrator.application.service.ProjectRemovalService;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.domain.enums.PipelineStatus;
import co.istad.orchestrator.service.port.input.TriggerDeploymentPipelineUseCase;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort.JenkinsLogChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** Knowing the id of somebody's project or deployment must not be enough to read or change its history. */
class DeploymentHistoryAccessTest {

    private final UUID projectId = UUID.randomUUID();
    private final Authentication owner = new TestingAuthenticationToken("owner", "n/a");
    private final Authentication stranger = new TestingAuthenticationToken("stranger", "n/a");
    private final TriggerDeploymentPipelineUseCase pipelines = mock(TriggerDeploymentPipelineUseCase.class);
    private final DeploymentPipelineRepositoryPort runs = mock(DeploymentPipelineRepositoryPort.class);
    private final JenkinsPipelinePort jenkins = mock(JenkinsPipelinePort.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
    private final MicroservicePipelineController controller =
            new MicroservicePipelineController(pipelines, runs, mock(ProjectCleanupMonitor.class), mock(ProjectRemovalService.class), guard);
    private DeploymentPipelineAggregate failed;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "jenkinsPipelinePort", jenkins);
        failed = DeploymentPipelineAggregate.triggerPipeline(projectId, UUID.randomUUID(), "x", "main");
        failed.setStatus(PipelineStatus.FAILED);
        when(runs.findAllByProjectIdOrderByCreatedAtDesc(projectId)).thenReturn(List.of(failed));
        when(runs.findById(failed.getId())).thenReturn(Optional.of(failed));
        when(guard.canAccessProject(projectId, owner)).thenReturn(true);
        // The stranger has a workspace of their own, so the check of the workspace alone lets them through
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void aStrangerCannotReadOrDeleteTheHistory() {
        assertEquals(403, controller.getProjectDeployments(projectId, stranger).getStatusCode().value());
        assertEquals(403, controller.clearFailedPipelineRuns(projectId, stranger).getStatusCode().value());
        assertEquals(404, controller.deletePipelineRun(failed.getId(), stranger).getStatusCode().value());
        assertEquals(404, controller.deletePipelineRun(UUID.randomUUID(), stranger).getStatusCode().value());
        assertEquals(404, controller.getBuildLog(failed.getId(), stranger).getStatusCode().value());
        verify(runs, never()).deleteById(any());
        verify(runs, never()).findAllByProjectIdOrderByCreatedAtDesc(any());
    }

    @Test
    void theOwnerCan() {
        assertEquals(200, controller.getProjectDeployments(projectId, owner).getStatusCode().value());
        assertEquals(204, controller.deletePipelineRun(failed.getId(), owner).getStatusCode().value());
        assertEquals(1, controller.clearFailedPipelineRuns(projectId, owner).getBody().get("deleted"));
        verify(runs, times(2)).deleteById(failed.getId());
    }

    @Test
    void theLogOfABuildIsOnlyGivenWhenItIsComplete() {
        assertEquals("", controller.getBuildLog(failed.getId(), owner).getBody().get("text"));
        failed.setJenkinsJobName("monolith-deploy-pipeline");
        failed.setBuildNumber(9);
        when(jenkins.fetchProgressiveLogs("monolith-deploy-pipeline", null, 9, 0L)).thenReturn(
                new JenkinsLogChunk(9, "half", 4, true, false, null), new JenkinsLogChunk(9, "all of it", 9, false, false, "FAILURE"));
        assertEquals("", controller.getBuildLog(failed.getId(), owner).getBody().get("text"));
        assertEquals("all of it", controller.getBuildLog(failed.getId(), owner).getBody().get("text"));
    }

    @Test
    void nothingIsStartedInTheNameOfSomebodyElsesProject() {
        var monolith = new MonolithDeployRequest(projectId, null, "me", "ws-mine", "shop", "https://github.com/x/shop",
                "main", ".", 3000, null, null, null, "[]", null, null, null);
        var microservices = new MicroservicesDeployRequest(projectId, null, "me", "ws-mine", "shop", null, null, null, "[]", null, null, null);
        for (ResponseEntity<Map<String, Object>> response : List.of(
                controller.deployMonolith(monolith, stranger), controller.destroyMonolith(monolith, stranger),
                controller.deployMicroservices(microservices, stranger), controller.destroyMicroservices(microservices, stranger),
                controller.rollbackMonolith(new MonolithRollbackRequest(projectId, failed.getId(), "me", "ws-mine", "shop"), stranger))) {
            assertEquals(403, response.getStatusCode().value());
            assertEquals("You do not have access to this project.", response.getBody().get("message"));
        }
        verifyNoInteractions(jenkins, pipelines);
        verify(runs, never()).save(any());
    }

    @Test
    void theLogOfAnOwnBuildCannotChangeSomebodyElsesRun() {
        when(jenkins.findBuildWorkspace(any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(Optional.of("ws-mine"));
        when(guard.canAccessNamespace("ws-mine", stranger)).thenReturn(true);
        when(jenkins.fetchProgressiveLogs(any(), any(), any(), anyLong()))
                .thenReturn(new JenkinsLogChunk(19, "", 0, false, false, "SUCCESS"));
        when(runs.findByJobAndQueueItemId("monolith-deploy-pipeline", 7)).thenReturn(Optional.of(failed));

        for (UUID named : new UUID[]{failed.getId(), null}) {
            SseEmitter emitter = controller.streamJenkinsLogs("monolith-deploy-pipeline", 7, 19, null, named, null, stranger);
            await().atMost(Duration.ofSeconds(15)).until(() -> Boolean.TRUE.equals(ReflectionTestUtils.getField(emitter, "complete")));
        }

        verify(runs, never()).save(any());
        assertEquals(PipelineStatus.FAILED, failed.getStatus());
    }
}

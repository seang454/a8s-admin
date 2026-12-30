package co.istad.orchestrator.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.application.rest.MicroservicePipelineController.MicroservicesDeployRequest;
import co.istad.orchestrator.application.rest.MicroservicePipelineController.MonolithDeployRequest;
import co.istad.orchestrator.application.service.ProjectCleanupMonitor;
import co.istad.orchestrator.application.service.ProjectRemovalService;
import co.istad.orchestrator.service.port.input.TriggerDeploymentPipelineUseCase;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** These endpoints are reachable through the gateway, so each one must check the caller itself. */
class MicroservicePipelineControllerAccessTest {

    private final UUID clusterId = UUID.randomUUID();
    private final Authentication user = new TestingAuthenticationToken("user", "n/a");
    private final TriggerDeploymentPipelineUseCase pipelines = mock(TriggerDeploymentPipelineUseCase.class);
    private final JenkinsPipelinePort jenkins = mock(JenkinsPipelinePort.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
    private final ProjectRemovalService removals = mock(ProjectRemovalService.class);
    private final MicroservicePipelineController controller = new MicroservicePipelineController(
            pipelines, mock(DeploymentPipelineRepositoryPort.class), mock(ProjectCleanupMonitor.class), removals, guard);

    private final MonolithDeployRequest monolith = new MonolithDeployRequest(UUID.randomUUID(), clusterId, "victim",
            "ws-theirs", "shop", "repo", "main", ".", 3000, null, null, null, "[]", null, null, null);
    private final MicroservicesDeployRequest microservices = new MicroservicesDeployRequest(UUID.randomUUID(), clusterId,
            "victim", "ws-theirs", "shop", null, null, null, "[]", null, null, null);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "jenkinsPipelinePort", jenkins);
        ReflectionTestUtils.setField(controller, "internalWebhookKey", "key");
    }

    @Test
    void aRefusedCallerCannotDeployOrDestroyAnything() {
        when(guard.canAccessProject(any(), any())).thenReturn(true);
        when(guard.findDeploymentRefusal("ws-theirs", clusterId.toString(), user)).thenReturn(Optional.of("No access."));

        for (ResponseEntity<Map<String, Object>> response : List.of(
                controller.deployMonolith(monolith, user), controller.destroyMonolith(monolith, user),
                controller.deployMicroservices(microservices, user), controller.destroyMicroservices(microservices, user))) {
            assertEquals(403, response.getStatusCode().value());
            assertEquals("No access.", response.getBody().get("message"));
        }
        verifyNoInteractions(jenkins, pipelines, removals);
    }

    @Test
    void anAllowedCallerCanDestroy() {
        when(guard.canAccessProject(monolith.projectId(), user)).thenReturn(true);
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());
        when(jenkins.triggerMonolithDelete(any())).thenReturn(
                new JenkinsPipelinePort.JenkinsTriggerResult(true, "monolith-deploy-pipeline", null, 1, "queued"));

        assertEquals(202, controller.destroyMonolith(monolith, user).getStatusCode().value());
    }

    @Test
    void removesTheAppEvenWhenJenkinsIsDown() {
        when(guard.canAccessProject(monolith.projectId(), user)).thenReturn(true);
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());
        when(jenkins.triggerMonolithDelete(any())).thenThrow(new IllegalStateException("down"));
        when(removals.removeMonolith(monolith.projectId(), "victim", "ws-theirs", "shop", "cluster-" + clusterId)).thenReturn(true, false);

        assertEquals(true, controller.destroyMonolith(monolith, user).getBody().get("triggered"));
        verify(removals, never()).forget(any());

        // then nothing was removed, and the project must stay
        assertEquals(502, controller.destroyMonolith(monolith, user).getStatusCode().value());
        verify(removals).forget(monolith.projectId());
    }

    @Test
    void gitPushesNeedTheInternalKey() {
        assertEquals(401, controller.webhookDeployMicroservices("wrong", microservices).getStatusCode().value());
        assertEquals(401, controller.webhookDeployMonolith("wrong", monolith).getStatusCode().value());
        assertEquals(401, controller.webhookDeployMonolith(null, monolith).getStatusCode().value());
        // the right key gets as far as the check of the repository
        assertEquals(400, controller.webhookDeployMonolith("key", monolith).getStatusCode().value());
        verifyNoInteractions(jenkins, pipelines);
    }
}

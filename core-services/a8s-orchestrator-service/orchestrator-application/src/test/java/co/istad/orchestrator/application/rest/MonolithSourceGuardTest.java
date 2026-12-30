package co.istad.orchestrator.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.application.rest.MicroservicePipelineController.MonolithDeployRequest;
import co.istad.orchestrator.application.service.ProjectCleanupMonitor;
import co.istad.orchestrator.application.service.ProjectRemovalService;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.service.port.input.TriggerDeploymentPipelineUseCase;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Users can call the pipeline without the project service, so what Jenkins downloads is checked here too. */
class MonolithSourceGuardTest {

    @ParameterizedTest
    @CsvSource({"https://github.com/x/shop,202", "https://gitlab.com/x/y/shop.git,202", "zip+https://a8s.test/api/v1/project-sources/Ab_9-x,202",
            ",400", "http://10.0.0.5/x,400", "https://github.com@evil.test/x,400", "zip+https://evil.test/api/v1/project-sources/x,400",
            "zip+https://a8s.test/api/v1/project-sources/../clusters,400", "zip+file:///etc/passwd,400", "file:///etc,400"})
    void onlyKnownSourcesReachJenkins(String source, int status) {
        TriggerDeploymentPipelineUseCase trigger = mock(TriggerDeploymentPipelineUseCase.class);
        when(trigger.triggerPipeline(any())).thenReturn(DeploymentPipelineAggregate.triggerPipeline(UUID.randomUUID(), UUID.randomUUID(), "x", "main"));
        WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());
        when(guard.canAccessProject(any(), any())).thenReturn(true);
        var controller = new MicroservicePipelineController(trigger, mock(DeploymentPipelineRepositoryPort.class), mock(ProjectCleanupMonitor.class), mock(ProjectRemovalService.class), guard);
        ReflectionTestUtils.setField(controller, "publicBaseUrl", "https://a8s.test/");

        var request = new MonolithDeployRequest(UUID.randomUUID(), UUID.randomUUID(), "u", "ws", "shop", source, "main", ".", 3000,
                "seang.shop", "main", "", "[]", true, true, true);
        assertEquals(status, controller.deployMonolith(request, new TestingAuthenticationToken("u", "n/a")).getStatusCode().value());
    }
}

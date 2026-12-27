package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.dto.DeployDatabaseRequest;
import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
import co.istad.dbaas.domain.enums.DatabaseEngine;
import co.istad.dbaas.domain.enums.DatabaseTopology;
import co.istad.dbaas.domain.enums.ResourceProfile;
import co.istad.dbaas.service.DatabaseAlreadyExistsException;
import co.istad.dbaas.service.port.input.DeployDatabaseUseCase;
import co.istad.dbaas.service.port.input.GetDatabaseDeploymentUseCase;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DatabaseDeploymentControllerTest {

    private final UUID id = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final Authentication user = new TestingAuthenticationToken("user", "n/a");
    private final DeployDatabaseUseCase deployments = mock(DeployDatabaseUseCase.class);
    private final GetDatabaseDeploymentUseCase lookup = mock(GetDatabaseDeploymentUseCase.class);
    private final WorkspaceOwnershipGuard ownership = mock(WorkspaceOwnershipGuard.class);
    private final PlanEntitlementGuard plan = mock(PlanEntitlementGuard.class);
    private final GitOpsDbClusterUseCase gitOps = mock(GitOpsDbClusterUseCase.class);
    private final DatabaseDeploymentController controller =
            new DatabaseDeploymentController(deployments, lookup, ownership, plan);

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "gitOpsDbClusterUseCase", gitOps);
        when(ownership.canAccessWorkspace(workspaceId, user)).thenReturn(true);
        when(ownership.canAccessNamespace("ws-mine", user)).thenReturn(true);
        when(ownership.canUseCluster("cluster-1", user)).thenReturn(true);
        when(plan.hasFeature(eq(user), any())).thenReturn(true);
        DatabaseDeploymentAggregate database = DatabaseDeploymentAggregate.builder()
                .id(id).workspaceId(workspaceId).name("shop").engine(DatabaseEngine.MYSQL).build();
        when(deployments.deployDatabase(any())).thenReturn(database);
        when(lookup.getDatabaseById(id)).thenReturn(Optional.of(database));
    }

    private int deployTo(String namespace) {
        return controller.deployDatabase(new DeployDatabaseRequest(workspaceId, "shop", DatabaseEngine.MYSQL, "8.4",
                DatabaseTopology.STANDALONE, ResourceProfile.SMALL_1C_2G, "10Gi", null, "cluster-1", namespace,
                "shop", "shop_user", "secret"), user).getStatusCode().value();
    }

    @Test
    void aDatabaseThatNeverReachedGitOpsIsNotKept() {
        doThrow(new IllegalStateException("GitHub is down")).when(gitOps).deploySingleDatabase(any(), any());
        assertEquals(503, deployTo("ws-mine"));

        doThrow(new DatabaseAlreadyExistsException("ws-mine", "shop")).when(gitOps).deploySingleDatabase(any(), any());
        assertEquals(409, deployTo("ws-mine"));

        verify(deployments, times(2)).deleteDatabase(id);
    }

    @Test
    void aSuccessfulDeployIsKept() {
        assertEquals(201, deployTo("ws-mine"));
        verify(deployments, never()).deleteDatabase(any());
    }

    @Test
    void nobodyCanDeployIntoSomeoneElsesNamespace() {
        assertEquals(403, deployTo("ws-theirs"));
        verifyNoInteractions(deployments, gitOps);
    }

    @Test
    void nobodyCanDeployToSomeoneElsesCluster() {
        when(ownership.canUseCluster("cluster-1", user)).thenReturn(false);
        assertEquals(403, deployTo("ws-mine"));

        DbClusterGitOpsController clusters = new DbClusterGitOpsController(gitOps, plan, ownership);
        when(gitOps.findTargetCluster(any())).thenReturn(Optional.of("cluster-1"));
        assertEquals(403, clusters.deployClusterDatabase("ws-mine", Map.of(), user).getStatusCode().value());

        verifyNoInteractions(deployments);
        verify(gitOps, never()).deployClusterDatabase(any(), any());
    }

    @Test
    void theRecordStaysWhenGitOpsCannotRemoveTheDatabase() {
        when(gitOps.deleteDatabaseDeployment(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("GitHub is down"));
        assertEquals(503, controller.deleteDatabase(id, null, null, user).getStatusCode().value());
        verify(deployments, never()).deleteDatabase(any());

        reset(gitOps);
        when(gitOps.deleteDatabaseDeployment(any(), any(), any(), any(), any())).thenReturn(Map.of("gitopsDeleted", true));
        assertEquals(200, controller.deleteDatabase(id, null, null, user).getStatusCode().value());
        verify(deployments).deleteDatabase(id);
    }
}

package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.dto.DeployDatabaseRequest;
import co.istad.dbaas.application.dto.DatabaseDeploymentResponse;
import co.istad.dbaas.application.service.DatabaseDiskService;
import co.istad.dbaas.application.service.DatabaseRuntimeService;
import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
import co.istad.dbaas.domain.enums.DatabaseEngine;
import co.istad.dbaas.domain.enums.DatabaseTopology;
import co.istad.dbaas.domain.enums.ResourceProfile;
import co.istad.dbaas.service.DatabaseAlreadyExistsException;
import co.istad.dbaas.service.port.input.DeployDatabaseUseCase;
import co.istad.dbaas.service.port.input.GetDatabaseDeploymentUseCase;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase.Placement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    private final DatabaseRuntimeService runtime = spy(new DatabaseRuntimeService());
    private final DatabaseDiskService disks = mock(DatabaseDiskService.class);
    private final DatabaseDeploymentController controller =
            new DatabaseDeploymentController(deployments, lookup, ownership, plan, runtime, disks);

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
        return deployTo(namespace, "cluster-1");
    }

    private int deployTo(String namespace, String cluster) {
        return controller.deployDatabase(new DeployDatabaseRequest(workspaceId, "shop", DatabaseEngine.MYSQL, "8.4",
                DatabaseTopology.STANDALONE, ResourceProfile.SMALL_1C_2G, "10Gi", null, cluster, namespace,
                "shop", "shop_user", "secret", true), "Bearer mine", user).getStatusCode().value();
    }

    @Test
    void withoutAChosenClusterTheDatabaseGoesToASharedOne() {
        when(ownership.findSharedCluster(user)).thenReturn(Optional.of("cluster-1"));
        assertEquals(201, deployTo("ws-mine", null));
        verify(gitOps).deploySingleDatabase(eq("ws-mine"), argThat(payload ->
                "cluster-1".equals(payload.get("targetClusterName")) && Boolean.TRUE.equals(payload.get("externalAccess"))));

        DbClusterGitOpsController clusters = new DbClusterGitOpsController(gitOps, plan, ownership, runtime, disks);
        when(gitOps.findTargetCluster(any())).thenReturn(Optional.empty());
        when(gitOps.deployClusterDatabase(any(), any())).thenReturn(Map.of());
        assertEquals(201, clusters.deployClusterDatabase("ws-mine", Map.of(), "Bearer mine", user).getStatusCode().value());
        verify(gitOps).deployClusterDatabase("ws-mine", Map.of("targetClusterName", "cluster-1"));
    }

    @Test
    void withoutASharedClusterNothingIsCreated() {
        when(ownership.findSharedCluster(user)).thenReturn(Optional.empty());
        assertEquals(503, deployTo("ws-mine", " "));
        verify(deployments, never()).deployDatabase(any());
        assertEquals(404, controller.getPublicPorts(null, user).getStatusCode().value());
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
    void publicPortsAreShownOnlyForClustersTheCallerCanUse() {
        when(gitOps.findPublicPorts("cluster-1")).thenReturn(new GitOpsDbClusterUseCase.PublicPorts(31000, 31100, 99));
        when(ownership.ownsCluster("1", user)).thenReturn(true);

        assertEquals(Map.of("first", 31000, "last", 31100, "free", 99, "ownCluster", true),
                controller.getPublicPorts("cluster-1", user).getBody());
        assertEquals(403, controller.getPublicPorts("cluster-2", user).getStatusCode().value());
    }

    @Test
    void aSuccessfulDeployIsKept() {
        assertEquals(201, deployTo("ws-mine"));
        verify(deployments, never()).deleteDatabase(any());
    }

    private static final Map<String, Object> DETAILS = Map.of("releaseName", "shop", "chartName", "a8s-postgresql",
            "namespace", "ws-mine", "targetClusterName", "cluster-1", "engine", "POSTGRESQL", "username", "shop_user",
            "databaseName", "shop_data", "serviceHost", "shop.ws-mine.svc", "servicePort", 5432);

    private DatabaseDeploymentResponse show(Map<String, Object> details, boolean ready) {
        when(gitOps.findSingleDatabase(id.toString())).thenReturn(Optional.of(details));
        doReturn(List.of(Map.of("ready", ready, "labels", Map.of(
                "app.kubernetes.io/instance", "shop", "app.kubernetes.io/name", "a8s-postgresql"))))
                .when(runtime).fetchPods("ws-mine", "cluster-1", "Bearer mine");
        return controller.getDatabaseById(id, "Bearer mine", user).getBody();
    }

    @Test
    void theRealStateAndConnectionAreShown() {
        DatabaseDeploymentResponse shown = show(DETAILS, true);
        assertEquals("RUNNING", shown.status());
        assertEquals("shop_user", shown.username());
        assertEquals("shop_data", shown.databaseName());
        assertEquals("shop.ws-mine.svc", shown.serviceHost());
        assertEquals(5432, shown.servicePort());
        assertEquals(List.of(), shown.publicHostnames());
        assertNull(shown.publicReady());
        assertEquals("PROVISIONING", show(DETAILS, false).status());
    }

    @Test
    void thePublicAddressIsOnlyCalledReadyWhenItWasSeenWorking() {
        Map<String, Object> details = new HashMap<>(DETAILS);
        details.put("externalHost", "shop-db-ws-mine.example.test");
        details.put("externalPort", 443);
        doReturn(true).when(runtime).acceptsPublicConnections("shop-db-ws-mine.example.test", 443, "POSTGRESQL");

        assertEquals(true, show(details, true).publicReady());
        assertEquals(443, show(details, true).publicPort());
        assertEquals(false, show(details, false).publicReady());
    }

    @Test
    void aNamespaceIsAskedForOnlyOnceForTheWholeList() {
        DatabaseDeploymentAggregate database = lookup.getDatabaseById(id).orElseThrow();
        when(lookup.getDatabasesByWorkspaceId(workspaceId)).thenReturn(List.of(database, database));
        when(gitOps.findSingleDatabase(id.toString())).thenReturn(Optional.of(DETAILS));
        doReturn(null).when(runtime).fetchPods(any(), any(), any());

        List<DatabaseDeploymentResponse> shown = controller.getDatabasesByWorkspace(workspaceId, "Bearer mine", user).getBody();
        assertEquals(List.of("UNKNOWN", "UNKNOWN"), shown.stream().map(DatabaseDeploymentResponse::status).toList());
        verify(runtime, times(1)).fetchPods(any(), any(), any());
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

        DbClusterGitOpsController clusters = new DbClusterGitOpsController(gitOps, plan, ownership, runtime, disks);
        when(gitOps.findTargetCluster(any())).thenReturn(Optional.of("cluster-1"));
        assertEquals(403, clusters.deployClusterDatabase("ws-mine", Map.of(), "Bearer mine", user).getStatusCode().value());

        verifyNoInteractions(deployments);
        verify(gitOps, never()).deployClusterDatabase(any(), any());
    }

    @Test
    void aClusterShowsItsRealStateAndWhetherItsPublicAddressWorks() {
        DbClusterGitOpsController clusters = new DbClusterGitOpsController(gitOps, plan, ownership, runtime, disks);
        when(gitOps.getCluster("ws-mine", "shop")).thenReturn(Optional.of(Map.of("releaseName", "shop", "engine", "POSTGRESQL",
                "namespace", "ws-mine", "targetClusterName", "cluster-1", "instances", 1, "status", "SYNCING",
                "externalHost", "shop-cluster-ws-mine.example.test", "externalPort", 443)));
        doReturn(true).when(runtime).acceptsPublicConnections("shop-cluster-ws-mine.example.test", 443, "POSTGRESQL");

        doReturn(List.of(Map.of("name", "shop-postgresql-1", "ready", true))).when(runtime).fetchPods("ws-mine", "cluster-1", "Bearer mine");
        Map<?, ?> running = (Map<?, ?>) clusters.getClusterDeployment("ws-mine", "shop", "Bearer mine", user).getBody();
        assertEquals("DEPLOYED", running.get("status"));
        assertEquals(1, running.get("readyPods"));
        assertEquals(true, running.get("publicReady"));

        doReturn(List.of()).when(runtime).fetchPods("ws-mine", "cluster-1", "Bearer mine");
        Map<?, ?> missing = (Map<?, ?>) clusters.getClusterDeployment("ws-mine", "shop", "Bearer mine", user).getBody();
        assertEquals("PROVISIONING", missing.get("status"));
        assertEquals(false, missing.get("publicReady"));
        assertEquals(403, clusters.getClusterDeployment("ws-theirs", "shop", "Bearer mine", user).getStatusCode().value());
    }

    @Test
    void theDisksGoWithTheDatabase() {
        Map<String, Object> deleted = Map.of("gitopsDeleted", true, "placement", new Placement("cluster-1", "ws-mine", "shop", null));
        when(gitOps.deleteDatabaseDeployment(any(), any(), any(), any(), any())).thenReturn(deleted);
        when(disks.delete(deleted, "Bearer mine")).thenReturn(true);
        Map<?, ?> shown = (Map<?, ?>) controller.deleteDatabase(id, null, "ws-mine", "Bearer mine", user).getBody();
        assertEquals(true, shown.get("disksDeleted"));
        assertNull(shown.get("placement"));

        DbClusterGitOpsController clusters = new DbClusterGitOpsController(gitOps, plan, ownership, runtime, disks);
        when(gitOps.deleteClusterDatabase("ws-mine", "shop", null)).thenReturn(Optional.of(Map.of("deleted", true)));
        assertEquals(Map.of("deleted", true, "disksDeleted", false),
                clusters.deleteClusterDeployment("ws-mine", "shop", null, "Bearer mine", user).getBody());
        assertEquals(403, clusters.deleteClusterDeployment("ws-theirs", "shop", null, "Bearer mine", user).getStatusCode().value());
        verify(disks, times(2)).delete(any(), any());
    }

    @Test
    void noDatabaseStartsOnTheDisksOfAnother() {
        Placement place = new Placement("cluster-1", "ws-mine", "shop", null);
        when(gitOps.findPlacement(eq(false), eq("ws-mine"), any())).thenReturn(Optional.of(place));
        when(disks.findObstacle(place, "Bearer mine")).thenReturn(Optional.of("left over"));
        assertEquals(409, deployTo("ws-mine"));
        verify(deployments, never()).deployDatabase(any());
        verify(gitOps, never()).deploySingleDatabase(any(), any());

        Placement ha = new Placement("cluster-1", "ws-mine", "shop", "MONGODB");
        DbClusterGitOpsController clusters = new DbClusterGitOpsController(gitOps, plan, ownership, runtime, disks);
        when(gitOps.findTargetCluster(any())).thenReturn(Optional.of("cluster-1"));
        when(gitOps.findPlacement(eq(true), eq("ws-mine"), any())).thenReturn(Optional.of(ha));
        when(disks.findObstacle(ha, "Bearer mine")).thenReturn(Optional.of("left over"));
        assertEquals(409, clusters.deployClusterDatabase("ws-mine", Map.of(), "Bearer mine", user).getStatusCode().value());
        verify(gitOps, never()).deployClusterDatabase(any(), any());
    }

    @Test
    void theRecordStaysWhenGitOpsCannotRemoveTheDatabase() {
        when(gitOps.deleteDatabaseDeployment(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("GitHub is down"));
        assertEquals(503, controller.deleteDatabase(id, null, null, "Bearer mine", user).getStatusCode().value());
        verify(deployments, never()).deleteDatabase(any());

        reset(gitOps);
        when(gitOps.deleteDatabaseDeployment(any(), any(), any(), any(), any())).thenReturn(Map.of("gitopsDeleted", true));
        assertEquals(200, controller.deleteDatabase(id, null, null, "Bearer mine", user).getStatusCode().value());
        verify(deployments).deleteDatabase(id);
    }
}

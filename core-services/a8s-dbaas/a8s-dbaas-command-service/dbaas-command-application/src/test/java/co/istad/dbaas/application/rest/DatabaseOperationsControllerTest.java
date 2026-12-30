package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.service.DatabaseCommandException;
import co.istad.dbaas.application.service.DatabasePodClient;
import co.istad.dbaas.application.service.DatabaseRuntimeService;
import co.istad.dbaas.application.service.console.DatabaseConsoleService;
import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Change;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.NewPassword;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Ref;
import co.istad.dbaas.service.port.input.GetDatabaseDeploymentUseCase;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DatabaseOperationsControllerTest {

    private static final Map<String, Object> DATABASE = Map.of(
            "releaseName", "shop", "chartName", "a8s-mysql", "namespace", "ws-mine", "targetClusterName", "cluster-1");
    private static final String CLUSTER = "/api/v1/cluster/namespaces/ws-mine/clusters/ha";

    private final UUID id = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final Authentication user = new TestingAuthenticationToken("user", "n/a");
    private final String single = "/api/v1/database-deployments/" + id;
    private final ChangeDatabaseUseCase changes = mock(ChangeDatabaseUseCase.class);
    private final GetDatabaseDeploymentUseCase databases = mock(GetDatabaseDeploymentUseCase.class);
    private final GitOpsDbClusterUseCase gitOps = mock(GitOpsDbClusterUseCase.class);
    private final WorkspaceOwnershipGuard workspaces = mock(WorkspaceOwnershipGuard.class);
    private final DatabaseRuntimeService runtime = spy(new DatabaseRuntimeService());
    private final DatabasePodClient pods = mock(DatabasePodClient.class);
    private final MockMvc http = MockMvcBuilders.standaloneSetup(
            new DatabaseOperationsController(changes, databases, gitOps, workspaces, runtime, pods,
                    new DatabaseConsoleService(changes, runtime, pods))).build();

    @BeforeEach
    void setUp() {
        when(databases.getDatabaseById(id)).thenReturn(Optional.of(
                DatabaseDeploymentAggregate.builder().id(id).workspaceId(workspaceId).name("shop").build()));
        when(gitOps.findSingleDatabase(id.toString())).thenReturn(Optional.of(DATABASE));
        when(workspaces.canAccessWorkspace(workspaceId, user)).thenReturn(true);
        when(workspaces.canAccessNamespace("ws-mine", user)).thenReturn(true);
        servers(pod("shop-0", true));
    }

    private void servers(Map<String, Object> pod) {
        doReturn(List.of(pod)).when(runtime).fetchPods(any(), any(), any());
        when(pods.usage(any(), any(), any())).thenReturn(List.of(pod));
    }

    private static Map<String, Object> pod(String name, boolean ready) {
        return Map.of("name", name, "ready", ready, "creationTimestamp", "2026-01-01T00:00:00Z",
                "labels", Map.of("app.kubernetes.io/instance", "shop", "app.kubernetes.io/name", "a8s-mysql"));
    }

    private MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder request, String body) {
        return request.principal(user).header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON).content(body);
    }

    @Test
    void letsNobodyElseIn() throws Exception {
        when(workspaces.canAccessWorkspace(workspaceId, user)).thenReturn(false);
        when(workspaces.canAccessNamespace("ws-mine", user)).thenReturn(false);
        List<MockHttpServletRequestBuilder> requests = new ArrayList<>(List.of(
                patch(single), post(single + "/upgrade-version"), post(single + "/rotate-password"), post(single + "/restart"),
                patch(single + "/settings"), get("/api/v1/databases/" + id + "/metrics"),
                get("/api/v1/databases/" + id + "/logs"), get(CLUSTER + "/logs"), get("/api/v1/databases/" + id + "/credentials"),
                post(single + "/console/query"), post(single + "/console/test"), get("/api/v1/databases/" + id + "/console/namespaces"),
                get("/api/v1/databases/" + id + "/console/objects"), get("/api/v1/databases/" + id + "/console/data?objectName=t"),
                get(CLUSTER + "/console/deployment"), get(CLUSTER + "/console/credentials"), post(CLUSTER + "/console/test"),
                get(CLUSTER + "/console/namespaces"), get(CLUSTER + "/console/objects"), get(CLUSTER + "/console/data?objectName=t"),
                post(CLUSTER + "/console/query"),
                patch(CLUSTER), post(CLUSTER + "/rotate-password"), patch(CLUSTER + "/settings"), get(CLUSTER + "/metrics")));
        for (MockHttpServletRequestBuilder request : requests) {
            http.perform(as(request, "{\"version\":\"8.4\"}")).andExpect(status().isForbidden());
        }
        verifyNoInteractions(changes, pods);
    }

    @Test
    void opensTheConsoleOfACluster() throws Exception {
        Ref ref = Ref.cluster("ws-mine", "c1");
        when(gitOps.getCluster("ws-mine", "c1")).thenReturn(Optional.of(Map.of("releaseName", "shop", "name", "My shop", "engine", "MYSQL",
                "namespace", "ws-mine", "targetClusterName", "cluster-1", "username", "root", "databaseName", "shop", "instances", 1)));
        when(changes.currentPassword(ref)).thenReturn("Secret-Pass-1");
        servers(Map.of("name", "shop-mysql-pxc-0", "ready", true, "status", "Running", "labels", Map.of()));
        when(pods.run(eq("cluster-1"), eq("ws-mine"), eq("shop-mysql-pxc-0"), eq("pxc"), any(), eq("Bearer t")))
                .thenReturn("<resultset x>\n<row>\n<field name=\"a\">shop</field>\n</row>\n</resultset>");
        String address = "/api/v1/cluster/namespaces/ws-mine/clusters/c1/console";
        http.perform(as(get(address + "/deployment"), "")).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("c1")).andExpect(jsonPath("$.projectName").value("My shop"))
                .andExpect(jsonPath("$.deploymentMode").value("cluster")).andExpect(jsonPath("$.status").value("RUNNING"))
                .andExpect(jsonPath("$.password").doesNotExist());
        http.perform(as(get(address + "/credentials"), "")).andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("root")).andExpect(jsonPath("$.password").isEmpty());
        http.perform(as(get(address + "/namespaces"), "")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value("shop"));
        http.perform(as(post(address + "/query"), "{\"query\":\"select 1\"}")).andExpect(status().isOk());
    }

    @Test
    void opensTheConsoleWithoutShowingThePassword() throws Exception {
        when(gitOps.findSingleDatabase(id.toString())).thenReturn(Optional.of(Map.of("releaseName", "shop", "chartName", "a8s-mysql", "engine", "MYSQL",
                "namespace", "ws-mine", "targetClusterName", "cluster-1", "username", "shop_user", "databaseName", "shop")));
        when(changes.currentPassword(Ref.single(id.toString()))).thenReturn("Secret-Pass-1");
        when(pods.run(eq("cluster-1"), eq("ws-mine"), eq("shop-0"), eq("mysql"), any(), eq("Bearer t")))
                .thenReturn("<resultset x>\n<row>\n<field name=\"a\">shop</field>\n</row>\n</resultset>");
        http.perform(as(get("/api/v1/databases/" + id + "/credentials"), "")).andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("shop_user")).andExpect(jsonPath("$.engine").value("mysql"))
                .andExpect(jsonPath("$.password").isEmpty());
        http.perform(as(get("/api/v1/databases/" + id + "/console/namespaces"), "")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value("shop"));
        http.perform(as(post(single + "/console/query"), "{\"query\":\"select 1\"}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows[0].a").value("shop"));
    }

    @Test
    void understandsWhatTheWebsiteSends() throws Exception {
        http.perform(as(patch(single), "{\"sizeProfile\":\"large\",\"networkPolicyEnabled\":false}")).andExpect(status().isAccepted());
        verify(changes).change(Ref.single(id.toString()), new Change("LARGE_4C_8G", null, null, false, null));
        http.perform(as(patch(CLUSTER), "{\"instances\":5}")).andExpect(status().isAccepted());
        verify(changes).change(Ref.cluster("ws-mine", "ha"), new Change(null, null, 5, null, null));
        http.perform(as(patch(single), "{\"sizeProfile\":\"huge\"}")).andExpect(status().isBadRequest());
    }

    @Test
    void changesThePasswordInTheRunningPod() throws Exception {
        when(changes.changePassword(eq(Ref.single(id.toString())), eq(null), any())).thenAnswer(call -> {
            ((ChangeDatabaseUseCase.ScriptRunner) call.getArgument(2)).run(DATABASE, "mysql", "script");
            return new NewPassword("shop_user", "Second-Pass-123");
        });
        http.perform(as(post(single + "/rotate-password"), "{}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.password").value("Second-Pass-123"));
        verify(pods).run("cluster-1", "ws-mine", "shop-0", "mysql", "script", "Bearer t");

        servers(pod("shop-0", false));
        http.perform(as(post(single + "/rotate-password"), "{}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("The database must be running to change its password."));
    }

    @Test
    void promisesAClusterNoPasswordItsOperatorWouldNotSet() throws Exception {
        when(changes.changePassword(eq(Ref.cluster("ws-mine", "ha")), any(), any())).thenReturn(new NewPassword("root", "Second-Pass-123"));
        for (String engine : List.of("MYSQL", "POSTGRESQL")) {
            when(gitOps.getCluster("ws-mine", "ha")).thenReturn(Optional.of(Map.of("releaseName", "ha", "engine", engine,
                    "instances", 2, "namespace", "ws-mine", "targetClusterName", "cluster-1", "createdAt", "2026-01-01T00:00:00Z")));
            String server = "ha-" + engine.toLowerCase() + "-";
            doReturn(List.of(pod(server + 1, true), pod(server + 2, false))).when(runtime).fetchPods(any(), any(), any());
            http.perform(as(post(CLUSTER + "/rotate-password"), "{}"))
                    .andExpect(engine.equals("MYSQL") ? status().isConflict() : status().isOk());
        }
        doReturn(null).when(runtime).fetchPods(any(), any(), any());
        http.perform(as(post(CLUSTER + "/rotate-password"), "{}")).andExpect(status().isConflict());
    }

    @Test
    void restartsAndMeasuresTheRightPod() throws Exception {
        http.perform(as(post(single + "/restart"), "")).andExpect(status().isAccepted());
        verify(pods).restart("cluster-1", "ws-mine", "shop-0", "Bearer t");
        http.perform(as(get("/api/v1/databases/" + id + "/metrics"), "")).andExpect(status().isOk())
                .andExpect(jsonPath("$.servers[0].name").value("shop-0")).andExpect(jsonPath("$.servers[0].labels").doesNotExist());

        when(pods.usage(any(), any(), any())).thenReturn(null);
        http.perform(as(get("/api/v1/databases/" + id + "/metrics"), "")).andExpect(status().isConflict());
    }

    @Test
    void showsTheLogOfTheRightPod() throws Exception {
        when(pods.logs("cluster-1", "ws-mine", "shop-0", 200, "Bearer t")).thenReturn("2026-01-01T00:00:00Z ready");
        http.perform(as(get("/api/v1/databases/" + id + "/logs"), "")).andExpect(status().isOk())
                .andExpect(jsonPath("$.servers[0].name").value("shop-0"))
                .andExpect(jsonPath("$.servers[0].log").value("2026-01-01T00:00:00Z ready"));
        doReturn(null).when(runtime).fetchPods(any(), any(), any());
        http.perform(as(get("/api/v1/databases/" + id + "/logs"), "")).andExpect(status().isConflict());
    }

    @Test
    void saysWhyAChangeFailed() throws Exception {
        when(changes.change(any(), any())).thenThrow(new IllegalStateException("GitHub returned HTTP 401: token"));
        http.perform(as(patch(single), "{}")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("token"))));
        doThrow(new DatabaseCommandException("The cluster cannot be reached right now. Please try again."))
                .when(pods).restart(any(), any(), any(), any());
        http.perform(as(post(single + "/restart"), "")).andExpect(status().isConflict());
    }
}

package co.istad.workspace.application.service;

import co.istad.workspace.application.rest.ProjectRuntimeController;
import co.istad.workspace.application.service.ProjectRuntimeService.State;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectRuntimeServiceTest {

    private final UUID owner = UUID.randomUUID();
    private final UUID cluster = UUID.randomUUID();
    private final ProjectAggregate project = ProjectAggregate.builder().id(UUID.randomUUID()).workspaceId(UUID.randomUUID())
            .userUuid(owner).name("My Shop").architectureType("MONOLITHIC").status("DEPLOYED").build();
    private final ProjectDeploySettingsService settings = mock(ProjectDeploySettingsService.class);
    private final ProjectRuntimeService service = new ProjectRuntimeService(settings);
    private final List<String> asked = new ArrayList<>();
    private volatile String pods = "{\"reachable\":true,\"pods\":[]}";
    private HttpServer server;

    @BeforeEach
    void setUp() throws Exception {
        when(settings.find(any())).thenReturn(Optional.of(ProjectDeploySettings.UNKNOWN.withTargetClusterId("cluster-" + cluster)));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().toString());
            byte[] body = (exchange.getRequestURI().getPath().endsWith("pod-logs") ? "{\"logs\":\"hello\\nworld\",\"error\":null}" : pods)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        ReflectionTestUtils.setField(service, "clusterServiceUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private static Map<String, Object> pod(String app, String name, boolean ready, String reason, int restarts, String created) {
        Map<String, Object> pod = new HashMap<>(Map.of("name", name, "ready", ready, "status", "Running", "restarts", restarts,
                "creationTimestamp", created, "labels", Map.of("platform.devops/project-name", app)));
        if (!reason.isEmpty()) {
            pod.put("reason", reason);
            pod.put("exitCode", 3);
        }
        return pod;
    }

    @ParameterizedTest
    @CsvSource({"true,'',0,RUNNING", "true,'',9,RUNNING", "false,'',0,STARTING", "false,ContainerCreating,0,STARTING", "false,Unschedulable,0,STARTING",
            "false,CrashLoopBackOff,4,CRASHING", "false,Error,1,CRASHING", "false,OOMKilled,1,CRASHING", "false,ImagePullBackOff,0,CRASHING", "false,'',3,CRASHING"})
    void theStateFollowsTheNewestPod(boolean ready, String reason, int restarts, State expected) {
        assertEquals(expected, service.read(project, List.of(pod("my-shop", "a", ready, reason, restarts, "2026-12-30T01:00:00Z"))).state());
    }

    @Test
    void anUpdateThatCrashesIsNotShownAsRunningNorAsDown() {
        var runtime = service.read(project, List.of(
                pod("my-shop", "old", true, "", 0, "2026-12-30T01:00:00Z"),
                pod("my-shop", "new", false, "CrashLoopBackOff", 4, "2026-12-30T02:00:00Z")));
        assertEquals(State.UPDATE_FAILING, runtime.state());
        assertEquals("CrashLoopBackOff", runtime.reason());
        assertEquals(3, runtime.exitCode());
        assertEquals(List.of("new", "old"), runtime.pods().stream().map(ProjectRuntimeService.Pod::name).toList());
    }

    @Test
    void otherAppsAndSilenceAreNotMistaken() {
        assertEquals(State.NONE, service.read(project, List.of(pod("my-shop-2", "x", true, "", 0, "2026"))).state());
        assertEquals(State.UNKNOWN, service.read(project, (List<Map<String, Object>>) null).state());
        pods = "{\"reachable\":false,\"pods\":[]}";
        assertEquals(State.UNKNOWN, service.read(project, "ws-a", null).state());
        server.stop(0);
        assertEquals(State.UNKNOWN, service.read(project, "ws-a", null).state());
    }

    @Test
    void onlyTheOwnerReadsAndOnlyTheLogOfTheProject() {
        GetProjectUseCase projects = mock(GetProjectUseCase.class);
        GetWorkspaceUseCase workspaces = mock(GetWorkspaceUseCase.class);
        WorkspaceAggregate workspace = mock(WorkspaceAggregate.class);
        when(workspace.getId()).thenReturn(project.getWorkspaceId());
        when(workspace.getNamespace()).thenReturn("ws-a");
        when(projects.getProjectById(project.getId())).thenReturn(Optional.of(project));
        when(workspaces.getWorkspaceById(project.getWorkspaceId())).thenReturn(Optional.of(workspace));
        var controller = new ProjectRuntimeController(projects, workspaces, service, null);
        var admin = new TestingAuthenticationToken("admin", "n/a", "ROLE_ADMIN");
        var stranger = new TestingAuthenticationToken("stranger", "n/a");
        pods = "{\"reachable\":true,\"pods\":[{\"name\":\"my-shop-1\",\"ready\":true,\"labels\":{\"platform.devops/project-name\":\"my-shop\"}},"
                + "{\"name\":\"secret-1\",\"ready\":true,\"labels\":{\"platform.devops/project-name\":\"secret\"}}]}";

        assertEquals(403, controller.getRuntime(project.getId(), null, stranger).getStatusCode().value());
        assertEquals(403, controller.getLog(project.getId(), "my-shop-1", 100, null, stranger).getStatusCode().value());
        assertEquals(404, controller.getRuntime(UUID.randomUUID(), null, admin).getStatusCode().value());
        assertTrue(asked.isEmpty());

        assertEquals(404, controller.getLog(project.getId(), "secret-1", 100, null, admin).getStatusCode().value());
        assertTrue(asked.stream().noneMatch(url -> url.contains("pod-logs")));
        assertEquals(Map.of("logs", "hello\nworld", "error", ""), controller.getLog(project.getId(), "my-shop-1", 99_999, null, admin).getBody());
        assertTrue(asked.getLast().contains("tailLines=2000") && asked.getLast().contains("clusterId=" + cluster), asked.getLast());
    }

    @ParameterizedTest
    @ValueSource(strings = {"shop", "my-shop-2", "a", "abcdefghijklmnopqrstuvwxyz-12345"})
    void usableNames(String name) {
        assertTrue(ProjectNames.isValid(name));
        assertEquals(name, ProjectNames.deployedName(name));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "Python Flask", "Shop", "2shop", "-shop", "shop-", "my--shop", "my_shop", "shop.com", "ហាង", "abcdefghijklmnopqrstuvwxyz-123456", "shop\n"})
    void unusableNames(String name) {
        assertFalse(ProjectNames.isValid(name));
    }
}

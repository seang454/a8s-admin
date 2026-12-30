package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.service.ProjectDeploySettings.EnvVar;
import co.istad.workspace.application.service.ProjectDeploySettingsService;
import co.istad.workspace.application.service.SettingsEncryptor;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.CreateProjectUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import co.istad.workspace.service.port.input.UpdateProjectStatusUseCase;
import co.istad.workspace.service.port.output.ProjectDeploySettingsPort;
import co.istad.workspace.service.port.output.ProjectRepositoryPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** Settings saved on the project's page must come back, stay secret in the database, and reach every build. */
class ProjectSettingsControllerTest {

    private static final String CLUSTER = "422c5b94-6370-4698-9af7-da32aa374a49";

    @TempDir
    private Path home;

    private final ObjectMapper json = new ObjectMapper();
    private final UUID projectId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final Authentication admin = new TestingAuthenticationToken("admin", "n/a", "ROLE_ADMIN");
    private final Authentication stranger = new TestingAuthenticationToken("stranger", "n/a");
    private final Map<UUID, String> database = new HashMap<>();
    private final GetProjectUseCase getProject = mock(GetProjectUseCase.class);
    private final UpdateProjectStatusUseCase updateStatus = mock(UpdateProjectStatusUseCase.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);

    private volatile String runs = "[{\"status\":\"SUCCESS\",\"clusterId\":\"" + CLUSTER + "\"}]";
    private volatile JsonNode build;
    private volatile String pushKey;
    private volatile JsonNode rollback;
    private volatile int rollbackStatus = 202;
    private HttpServer orchestrator;
    private ProjectDeploySettingsService settings;
    private MonolithBuildStarter starter;
    private final co.istad.workspace.application.service.ProjectSourceArchives archives =
            mock(co.istad.workspace.application.service.ProjectSourceArchives.class);
    private ProjectSettingsController page;
    private WorkspaceAggregate workspace;
    private GetWorkspaceUseCase getWorkspace;

    @BeforeEach
    void setUp() throws Exception {
        orchestrator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        orchestrator.createContext("/", exchange -> {
            byte[] request = exchange.getRequestBody().readAllBytes();
            boolean push = exchange.getRequestURI().getPath().endsWith("/monolithic/webhook-deploy");
            boolean deploy = push || exchange.getRequestURI().getPath().endsWith("/monolithic/deploy");
            if (push) {
                pushKey = exchange.getRequestHeaders().getFirst("X-A8S-Internal-Key");
            }
            if (deploy) {
                build = json.readTree(request);
            }
            if (exchange.getRequestURI().getPath().endsWith("/monolithic/rollback")) {
                rollback = json.readTree(request);
                byte[] answer = "{\"message\":\"from the orchestrator\",\"queueItemId\":8}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(rollbackStatus, answer.length);
                exchange.getResponseBody().write(answer);
                exchange.close();
                return;
            }
            byte[] body = (deploy ? "{\"triggered\":true,\"queueItemId\":7}" : "{\"runs\":" + runs + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        orchestrator.start();
        String url = "http://127.0.0.1:" + orchestrator.getAddress().getPort();

        workspace = mock(WorkspaceAggregate.class);
        when(workspace.getId()).thenReturn(workspaceId);
        when(workspace.getNamespace()).thenReturn("ws-seang");
        getWorkspace = mock(GetWorkspaceUseCase.class);
        when(getWorkspace.getWorkspaceById(workspaceId)).thenReturn(Optional.of(workspace));
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());

        settings = service(home.resolve(".a8s/key"));
        starter = new MonolithBuildStarter(updateStatus, json, archives);
        ReflectionTestUtils.setField(starter, "orchestratorServiceUrl", url);
        ReflectionTestUtils.setField(starter, "defaultPlatformDomain", "seang.shop");
        page = new ProjectSettingsController(getProject, getWorkspace, guard, settings, starter, archives);
        ReflectionTestUtils.setField(page, "orchestratorServiceUrl", url);
        givenProject("FAILED");
    }

    @AfterEach
    void tearDown() {
        orchestrator.stop(0);
    }

    private ProjectDeploySettingsService service(Path keyFile) {
        return new ProjectDeploySettingsService(new ProjectDeploySettingsPort() {
            public Optional<String> find(UUID id) { return Optional.ofNullable(database.get(id)); }
            public void save(UUID id, String text) { database.put(id, text); }
            public void delete(UUID id) { database.remove(id); }
        }, new SettingsEncryptor("", keyFile), json);
    }

    private void givenProject(String status) {
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(ProjectAggregate.builder()
                .id(projectId).workspaceId(workspaceId).userUuid(ownerId).name("shop").architectureType("MONOLITHIC")
                .repoUrl("https://github.com/x/shop").branch("master").appPort(3000).status(status).build()));
    }

    private ResponseEntity<Map<String, Object>> save(EnvVar... envVars) {
        return page.saveEnvironment(projectId, new ProjectSettingsController.EnvironmentRequest(List.of(envVars)), admin);
    }

    @Test
    void aPushStartsTheSameBuildAsARedeploy() {
        ProjectAggregate project = getProject.getProjectById(projectId).orElseThrow();
        save(new EnvVar("API_URL", "https://api.test/", false));
        // the cluster is only known once the project was deployed with its settings
        assertEquals(409, page.redeployAfterPush(project, "main", "key").getStatusCode().value());
        assertNull(build);

        settings.save(projectId, settings.find(projectId).orElseThrow().withTargetClusterId(CLUSTER));
        assertEquals(202, page.redeployAfterPush(project, "refs/tags/v2", "key").getStatusCode().value());
        assertEquals("refs/tags/v2", build.get("branch").asText());
        assertEquals("cluster-" + CLUSTER, build.get("targetCluster").asText());
        assertTrue(build.get("envJson").asText().contains("https://api.test/"));
        assertEquals("key", pushKey);

        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(ProjectAggregate.builder()
                .id(projectId).workspaceId(workspaceId).userUuid(ownerId).name("shop").architectureType("MONOLITHIC").build()));
        assertEquals(409, page.redeployAfterPush(getProject.getProjectById(projectId).orElseThrow(), "main", "key").getStatusCode().value());
    }

    @Test
    void savedSettingsComeBackButAreNotReadableInTheDatabase() {
        List<EnvVar> saved = List.of(new EnvVar("API_URL", "https://api.test/", false), new EnvVar("DB_PASSWORD", "hunter2", true));
        assertEquals(200, save(saved.toArray(EnvVar[]::new)).getStatusCode().value());

        Map<String, Object> shown = page.getEnvironment(projectId, admin).getBody();
        assertEquals(projectId.toString(), shown.get("projectId"));
        assertEquals(saved, shown.get("envVars"));
        assertFalse(database.get(projectId).contains("hunter2") || database.get(projectId).contains("API_URL"));

        // The same key is used after a restart. Another key, or another project's row, gives an error and not "no settings".
        assertEquals(saved, service(home.resolve(".a8s/key")).find(projectId).orElseThrow().envVars());
        assertThrows(IllegalStateException.class, () -> service(home.resolve("other")).find(projectId));
        UUID other = UUID.randomUUID();
        database.put(other, database.get(projectId));
        assertThrows(IllegalStateException.class, () -> settings.find(other));

        save();
        assertEquals(List.of(), page.getEnvironment(projectId, admin).getBody().get("envVars"));
    }

    @Test
    void theRequestOfThePageIsUnderstood() throws Exception {
        var answer = MockMvcBuilders.standaloneSetup(page).build().perform(put("/api/v1/projects/" + projectId + "/environment")
                .principal(admin).contentType("application/json")
                .content("{\"envVars\":[{\"name\":\"A\",\"value\":\"b\",\"secret\":true},{\"name\":\"B\",\"value\":null}]}"))
                .andReturn().getResponse();

        assertEquals(200, answer.getStatus());
        assertEquals("{\"projectId\":\"" + projectId + "\",\"envCount\":2,\"envVars\":[{\"name\":\"A\",\"value\":\"b\",\"secret\":true},"
                + "{\"name\":\"B\",\"value\":\"\",\"secret\":false}]}", answer.getContentAsString());
    }

    @Test
    void nobodyElseCanReadChangeOrDeploy() {
        save(new EnvVar("API_URL", "x", false));
        String before = database.get(projectId);

        assertEquals(403, page.getEnvironment(projectId, stranger).getStatusCode().value());
        assertEquals(403, page.saveEnvironment(projectId, new ProjectSettingsController.EnvironmentRequest(List.of()), stranger)
                .getStatusCode().value());
        assertEquals(403, page.redeploy(projectId, null, stranger).getStatusCode().value());
        assertEquals(before, database.get(projectId));
        assertNull(build);
    }

    @Test
    void aNameThatCannotBeAVariableIsRefused() {
        assertEquals(400, save(new EnvVar("BAD-NAME", "x", false)).getStatusCode().value());
        assertFalse(Files.exists(home.resolve(".a8s/key")));
    }

    @Test
    void redeployBuildsWithTheSavedSettingsOnTheSameCluster() throws Exception {
        save(new EnvVar("API_URL", "https://api.test/", false));

        ResponseEntity<Map<String, Object>> response = page.redeploy(projectId, null, admin);

        assertEquals(202, response.getStatusCode().value());
        assertEquals(7, response.getBody().get("queueItemId"));
        assertEquals("cluster-" + CLUSTER, build.get("targetCluster").asText());
        assertEquals("c-422c5b94.seang.shop", build.get("platformDomain").asText());
        assertEquals("master", build.get("branch").asText());
        assertEquals("[{\"name\":\"API_URL\",\"value\":\"https://api.test/\",\"secret\":false}]", build.get("envJson").asText());
        verify(guard).findDeploymentRefusal("ws-seang", CLUSTER, admin);
        verify(updateStatus).updateProjectStatus(projectId, "DEPLOYING", "https://shop-ws-seang.c-422c5b94.seang.shop");
    }

    @Test
    void aLiveAppStaysLiveWhileItIsBuiltAgain() {
        givenProject("DEPLOYED");
        assertEquals(202, page.redeploy(projectId, null, admin).getStatusCode().value());
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());
    }

    @Test
    void redeployDoesNotGuess() {
        runs = "[]";
        assertEquals(409, page.redeploy(projectId, null, admin).getStatusCode().value());
        runs = "[{\"status\":\"RUNNING\",\"clusterId\":\"" + CLUSTER + "\"}]";
        assertEquals(409, page.redeploy(projectId, null, admin).getStatusCode().value());
        orchestrator.stop(0);
        assertEquals(503, page.redeploy(projectId, null, admin).getStatusCode().value());
        assertNull(build);
    }

    @Test
    void rollbackSendsWhatTheProjectSaysAndNotWhatTheCallerSays() {
        givenProject("DEPLOYED");
        UUID release = UUID.randomUUID();

        ResponseEntity<Map<String, Object>> response = page.rollback(projectId, release, null, admin);

        assertEquals(202, response.getStatusCode().value());
        assertEquals(8, response.getBody().get("queueItemId"));
        assertEquals(release.toString(), rollback.get("pipelineId").asText());
        assertEquals(projectId.toString(), rollback.get("projectId").asText());
        assertEquals(ownerId.toString(), rollback.get("userId").asText());
        assertEquals("ws-seang", rollback.get("workspaceId").asText());
        assertEquals("shop", rollback.get("projectName").asText());
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());
    }

    @Test
    void aRefusedRollbackKeepsItsReason() {
        rollbackStatus = 409;
        ResponseEntity<Map<String, Object>> refused = page.rollback(projectId, UUID.randomUUID(), null, admin);
        assertEquals(409, refused.getStatusCode().value());
        assertEquals("from the orchestrator", refused.getBody().get("message"));
        rollbackStatus = 500;
        assertEquals(503, page.rollback(projectId, UUID.randomUUID(), null, admin).getStatusCode().value());
    }

    @Test
    void noRollbackByStrangersOrDuringABuild() {
        assertEquals(403, page.rollback(projectId, UUID.randomUUID(), null, stranger).getStatusCode().value());
        runs = "[{\"status\":\"RUNNING\",\"clusterId\":\"" + CLUSTER + "\"}]";
        assertEquals(409, page.rollback(projectId, UUID.randomUUID(), null, admin).getStatusCode().value());
        assertNull(rollback);
    }

    @Test
    void theDeployFormAndThePageShareTheirSettings() {
        save(new EnvVar("FROM_PAGE", "1", false), new EnvVar("BOTH", "page", false));
        ProjectAggregate existing = getProject.getProjectById(projectId).orElseThrow();
        when(getProject.getProjectsByWorkspaceId(workspaceId)).thenReturn(List.of(existing));
        ProjectRepositoryPort repository = mock(ProjectRepositoryPort.class);
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
        var form = new MonolithDeployController(mock(CreateProjectUseCase.class), getProject, getWorkspace, null,
                mock(PlanEntitlementGuard.class), guard, repository, settings, starter, archives);

        form.deployMonolith(new MonolithDeployController.DeployMonolithRequest(ownerId.toString(), workspaceId, "shop",
                "https://github.com/x/shop", null, "main", "apps/web", null, 3000, CLUSTER, null, null, false,
                List.of(Map.of("name", "BOTH", "value", "form", "secret", true)), null, null, null), null, admin);
        String fromForm = build.get("envJson").asText();
        page.redeploy(projectId, null, admin);

        assertEquals("[{\"name\":\"FROM_PAGE\",\"value\":\"1\",\"secret\":false},{\"name\":\"BOTH\",\"value\":\"form\",\"secret\":true}]", fromForm);
        assertEquals(fromForm, build.get("envJson").asText());
        assertEquals("apps/web", build.get("rootDirectory").asText());
        verify(updateStatus, never()).updateProjectStatus(any(), eq("FAILED"), any());
    }
}

package co.istad.workspace.application.rest;

import co.istad.workspace.application.service.ProjectCleanupService;
import co.istad.workspace.application.service.ProjectDeploySettingsService;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.DeleteProjectUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Deleting a project must start its cleanup first, and must not hide a cleanup that cannot start. */
class ProjectDeleteCleanupTest {

    private final UUID projectId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final Authentication admin = new TestingAuthenticationToken("admin", "n/a", "ROLE_ADMIN");

    private final GetProjectUseCase getProject = mock(GetProjectUseCase.class);
    private final DeleteProjectUseCase deleteProject = mock(DeleteProjectUseCase.class);
    private final GetWorkspaceUseCase getWorkspace = mock(GetWorkspaceUseCase.class);
    private final List<String> steps = new CopyOnWriteArrayList<>();

    private volatile int status = 202;
    private volatile String reply = "{\"triggered\":true}";
    private HttpServer orchestrator;
    private ProjectCommandController projects;
    private MicroserviceCanvasController microservices;

    @BeforeEach
    void setUp() throws Exception {
        orchestrator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        orchestrator.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            steps.add(exchange.getRequestURI().getPath() + " " + body);
            byte[] response = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        orchestrator.start();

        WorkspaceAggregate workspace = mock(WorkspaceAggregate.class);
        when(workspace.getNamespace()).thenReturn("ws-seang-da9e24");
        when(getWorkspace.getWorkspaceById(workspaceId)).thenReturn(Optional.of(workspace));
        doAnswer(call -> steps.add("deleted")).when(deleteProject).deleteProject(projectId);

        ProjectCleanupService cleanup = new ProjectCleanupService(getWorkspace, getProject);
        ReflectionTestUtils.setField(cleanup, "orchestratorServiceUrl",
                "http://127.0.0.1:" + orchestrator.getAddress().getPort());
        projects = new ProjectCommandController(null, deleteProject, cleanup, mock(ProjectDeploySettingsService.class), null, getProject, null, null,
                mock(co.istad.workspace.application.service.ProjectSourceArchives.class));
        ReflectionTestUtils.setField(projects, "securityScannerServiceUrl", "http://127.0.0.1:1");
        microservices = new MicroserviceCanvasController(null, deleteProject, cleanup, null, getProject, getWorkspace, null, null, null);
    }

    @AfterEach
    void tearDown() {
        orchestrator.stop(0);
    }

    private void givenProject(String architecture) {
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(ProjectAggregate.builder()
                .id(projectId).workspaceId(workspaceId).userUuid(ownerId)
                .name("shop").architectureType(architecture).build()));
    }

    @Test
    void singleAppStartsItsCleanupBeforeItIsDeleted() {
        givenProject("MONOLITHIC");

        ResponseEntity<Map<String, Object>> response = projects.deleteProject(projectId, null, admin);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(true, response.getBody().get("cleanupStarted"));
        assertEquals(2, steps.size());
        assertTrue(steps.get(0).startsWith("/api/v1/pipelines/monolithic/destroy "));
        assertTrue(steps.get(0).contains("\"workspaceId\":\"ws-seang-da9e24\""));
        assertTrue(steps.get(0).contains("\"userId\":\"" + ownerId + "\""));
        assertTrue(steps.get(0).contains("\"projectName\":\"shop\""));
        assertEquals("deleted", steps.get(1));
    }

    @Test
    void microservicesStartTheirCleanupBeforeTheyAreDeleted() {
        givenProject("MICROSERVICES");

        assertEquals(204, microservices.deleteMicroserviceProject(projectId, null, admin).getStatusCode().value());
        assertTrue(steps.get(0).startsWith("/api/v1/pipelines/microservices/destroy "));
        assertEquals("deleted", steps.get(1));
    }

    @Test
    void anAppThatAnotherProjectSharesIsKept() {
        for (String architecture : List.of("MONOLITHIC", "MICROSERVICES")) {
            givenProject(architecture);
            ProjectAggregate deleted = getProject.getProjectById(projectId).orElseThrow();
            when(getProject.getProjectsByWorkspaceId(workspaceId)).thenReturn(List.of(deleted,
                    ProjectAggregate.builder().id(UUID.randomUUID()).name("Shop").build()));
        }

        ResponseEntity<Map<String, Object>> response = projects.deleteProject(projectId, null, admin);
        microservices.deleteMicroserviceProject(projectId, null, admin);

        assertEquals(true, response.getBody().get("appKept"));
        assertEquals(List.of("deleted", "deleted"), steps);
    }

    @Test
    void nothingIsDeletedWhenTheCleanupCannotStart() {
        status = 502;
        reply = "{\"triggered\":false}";

        givenProject("MONOLITHIC");
        ResponseEntity<Map<String, Object>> single = projects.deleteProject(projectId, null, admin);
        givenProject("MICROSERVICES");
        ResponseEntity<Map<String, Object>> many = microservices.deleteMicroserviceProject(projectId, null, admin);

        for (ResponseEntity<Map<String, Object>> response : List.of(single, many)) {
            assertEquals(503, response.getStatusCode().value());
            assertTrue(response.getBody().get("message").toString().startsWith("The project was not deleted"));
        }
        verify(deleteProject, never()).deleteProject(any());
    }

    @Test
    void anInstallationWithoutJenkinsCanStillDeleteProjects() {
        reply = "{\"triggered\":false,\"message\":\"Jenkins integration is disabled.\"}";
        givenProject("MONOLITHIC");

        ResponseEntity<Map<String, Object>> response = projects.deleteProject(projectId, null, admin);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(false, response.getBody().get("cleanupStarted"));
        verify(deleteProject).deleteProject(projectId);
    }
}

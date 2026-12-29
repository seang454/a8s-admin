package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.service.ProjectDeploySettingsService;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.CreateProjectUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import co.istad.workspace.service.port.input.UpdateProjectStatusUseCase;
import co.istad.workspace.service.port.output.ProjectRepositoryPort;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A deployment that did not start, or whose build failed, must not stay "deploying". */
class MonolithDeployFailureTest {

    private final UUID projectId = UUID.randomUUID();
    private final UUID workspaceId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final Authentication admin = new TestingAuthenticationToken("admin", "n/a", "ROLE_ADMIN");

    private final GetProjectUseCase getProject = mock(GetProjectUseCase.class);
    private final UpdateProjectStatusUseCase updateStatus = mock(UpdateProjectStatusUseCase.class);
    private final CreateProjectUseCase createProject = mock(CreateProjectUseCase.class);
    private final ProjectRepositoryPort repository = mock(ProjectRepositoryPort.class);

    private volatile int status = 202;
    private volatile String reply = "{\"triggered\":true,\"status\":\"RUNNING\"}";
    private HttpServer orchestrator;
    private MonolithDeployController deploy;
    private ProjectCommandController projects;

    @BeforeEach
    void setUp() throws Exception {
        orchestrator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        orchestrator.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] body = reply.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        orchestrator.start();
        String url = "http://127.0.0.1:" + orchestrator.getAddress().getPort();

        WorkspaceAggregate workspace = mock(WorkspaceAggregate.class);
        when(workspace.getId()).thenReturn(workspaceId);
        when(workspace.getNamespace()).thenReturn("ws-seang-da9e24");
        GetWorkspaceUseCase getWorkspace = mock(GetWorkspaceUseCase.class);
        when(getWorkspace.getWorkspaceById(workspaceId)).thenReturn(Optional.of(workspace));
        when(createProject.createProject(any())).thenReturn(ProjectAggregate.builder().id(projectId).userUuid(ownerId).name("shop").build());
        PlanEntitlementGuard plan = mock(PlanEntitlementGuard.class);
        when(plan.getLimit(any(), anyString(), anyInt())).thenReturn(0);
        WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());

        MonolithBuildStarter starter = new MonolithBuildStarter(updateStatus, new ObjectMapper());
        ReflectionTestUtils.setField(starter, "orchestratorServiceUrl", url);
        ReflectionTestUtils.setField(starter, "defaultPlatformDomain", "seang.shop");
        deploy = new MonolithDeployController(createProject, getProject, getWorkspace, null, plan, guard, repository,
                mock(ProjectDeploySettingsService.class), starter);
        projects = new ProjectCommandController(null, null, null, null, updateStatus, getProject, null, null);
        ReflectionTestUtils.setField(projects, "orchestratorServiceUrl", url);
    }

    @AfterEach
    void tearDown() {
        orchestrator.stop(0);
    }

    private ResponseEntity<Map<String, Object>> deploy() {
        return deploy("https://github.com/x/shop");
    }

    private ResponseEntity<Map<String, Object>> deploy(String repoUrl) {
        return deploy.deployMonolith(new MonolithDeployController.DeployMonolithRequest(ownerId.toString(), workspaceId, "shop",
                repoUrl, null, "main", null, null, 3000, UUID.randomUUID().toString(), null, null,
                false, null, null, null, null), null, admin);
    }

    private void givenExisting(String name, String repoUrl, String projectStatus) {
        ProjectAggregate existing = ProjectAggregate.builder().id(projectId).userUuid(ownerId).name(name)
                .architectureType("MONOLITHIC").repoUrl(repoUrl).branch("old").status(projectStatus).build();
        when(getProject.getProjectsByWorkspaceId(workspaceId)).thenReturn(List.of(existing));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void anotherAppCannotTakeANameInUse() {
        // "Shop!" is deployed as "shop" as well.
        for (String name : List.of("shop", "Shop!")) {
            givenExisting(name, "https://github.com/x/other", "FAILED");
            assertEquals(409, deploy().getStatusCode().value());
        }
        givenExisting("shop", "https://github.com/x/shop", "DEPLOYED");
        assertEquals(409, deploy().getStatusCode().value());
        verify(createProject, never()).createProject(any());
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());
    }

    @Test
    void tryingAgainAfterAFailedBuildContinuesWithTheSameProject() {
        for (String projectStatus : List.of("FAILED", "DEPLOYING")) {
            givenExisting("shop", "https://github.com/x/shop.git", projectStatus);
            ResponseEntity<Map<String, Object>> response = deploy();
            assertEquals(202, response.getStatusCode().value());
            assertEquals(projectId.toString(), response.getBody().get("projectId"));
        }
        verify(createProject, never()).createProject(any());
        verify(repository, org.mockito.Mockito.times(2)).save(org.mockito.ArgumentMatchers.argThat(saved -> "main".equals(saved.getBranch())));
    }

    @Test
    void jenkinsOnlyOpensRepositoriesOfAllowedSites() {
        for (String repoUrl : List.of("http://10.0.0.5/x/shop", "https://10.0.0.5/x/shop", "http://github.com/x/shop", "https://github.com:8443/x/shop",
                "https://github.com@evil.test/x/shop", "https://github.com.evil.test/x/shop", "file:///etc", "--upload-pack=touch", "git@github.com:x/shop.git")) {
            assertEquals(400, deploy(repoUrl).getStatusCode().value(), repoUrl);
        }
        verify(createProject, never()).createProject(any());
        for (String repoUrl : List.of("https://github.com/x/shop", "https://GitLab.com/x/y/shop.git")) {
            assertEquals(202, deploy(repoUrl).getStatusCode().value(), repoUrl);
        }
    }

    @Test
    void aStartedDeploymentIsNotMarkedAsFailed() {
        assertEquals(202, deploy().getStatusCode().value());
        verify(updateStatus, never()).updateProjectStatus(any(), eq("FAILED"), any());
    }

    @Test
    void aRefusedDeploymentIsMarkedAsFailedAndExplained() {
        status = 500;
        reply = "{\"message\":\"trace\"}";

        ResponseEntity<Map<String, Object>> response = deploy();

        assertEquals(503, response.getStatusCode().value());
        String message = response.getBody().get("message").toString();
        assertTrue(message.startsWith("The deployment could not be started"));
        assertFalse(message.contains("trace"));
        verify(updateStatus).updateProjectStatus(projectId, "FAILED", null);
    }

    @Test
    void aDeploymentThatJenkinsDidNotTakeIsMarkedAsFailed() {
        reply = "{\"triggered\":false,\"status\":\"FAILED\"}";

        deploy();

        verify(updateStatus).updateProjectStatus(projectId, "FAILED", null);
    }

    @Test
    void aProjectFollowsItsFailedBuild() {
        reply = "{\"runs\":[{\"pipelineId\":\"1\",\"status\":\"FAILED\"}]}";
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(project("DEPLOYING")));

        assertEquals("FAILED", projects.getProjectReleases(projectId, null).getBody().get(0).get("status"));

        verify(updateStatus).updateProjectStatus(projectId, "FAILED", null);
    }

    @Test
    void aRunningAppStaysDeployedWhenItsNextBuildFails() {
        reply = "{\"runs\":[{\"pipelineId\":\"2\",\"status\":\"FAILED\"},{\"pipelineId\":\"1\",\"status\":\"SUCCESS\"}]}";
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(project("DEPLOYED")));

        projects.getProjectReleases(projectId, null);

        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());
    }

    private void givenDeployingSince(String projectStatus, String since) {
        ProjectAggregate project = project(projectStatus);
        project.setUpdatedAt(java.time.Instant.parse(since));
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(project));
    }

    @Test
    void anOldFailureSaysNothingAboutTheNewDeployment() {
        givenDeployingSince("DEPLOYING", "2026-12-29T16:26:20Z");
        reply = "{\"runs\":[{\"pipelineId\":\"8\",\"buildNumber\":8,\"status\":\"FAILED\",\"updatedAt\":\"2026-12-29T15:42:38.126122Z\"}]}";
        projects.getProjectReleases(projectId, null);
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());

        reply = "{\"runs\":[{\"pipelineId\":\"9\",\"buildNumber\":9,\"status\":\"FAILED\",\"updatedAt\":\"2026-12-29T16:30:00Z\"}]}";
        projects.getProjectReleases(projectId, null);
        verify(updateStatus).updateProjectStatus(projectId, "FAILED", null);
    }

    @Test
    void aFailedProjectIsDeployingAgainWhileItsNewestBuildRuns() {
        givenDeployingSince("FAILED", "2026-12-29T16:26:24Z");
        reply = "{\"runs\":[{\"pipelineId\":\"9\",\"buildNumber\":9,\"status\":\"RUNNING\"},{\"pipelineId\":\"8\",\"status\":\"FAILED\"}]}";

        List<Map<String, Object>> builds = projects.getProjectReleases(projectId, null).getBody();

        verify(updateStatus).updateProjectStatus(projectId, "DEPLOYING", null);
        assertEquals(List.of("BUILDING", "FAILED"), builds.stream().map(build -> build.get("status")).toList());
    }

    @Test
    void aReportedFailureLeavesARunningAppAlone() {
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(project("DEPLOYED")));
        assertEquals("DEPLOYED", projects.updateProjectStatus(projectId, Map.of("status", "FAILED"), admin).getBody().get("status"));
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());

        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(project("DEPLOYING")));
        projects.updateProjectStatus(projectId, Map.of("status", "FAILED"), admin);
        verify(updateStatus).updateProjectStatus(projectId, "FAILED", null);
    }

    @Test
    void aBuildThatJenkinsNeverTookKeepsTheProjectFailed() {
        givenDeployingSince("FAILED", "2026-12-29T16:26:24Z");
        reply = "{\"runs\":[{\"pipelineId\":\"9\",\"status\":\"PENDING\"}]}";
        projects.getProjectReleases(projectId, null);
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());
    }

    private ProjectAggregate project(String projectStatus) {
        return ProjectAggregate.builder().id(projectId).workspaceId(workspaceId).userUuid(ownerId).name("shop")
                .architectureType("MONOLITHIC").status(projectStatus).deployUrl("https://shop.example").appPort(3000).build();
    }
}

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

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path home;
    private co.istad.workspace.application.service.ProjectSourceArchives archives;
    private volatile String sent = "";
    private volatile int status = 202;
    private volatile String reply = "{\"triggered\":true,\"status\":\"RUNNING\"}";
    private HttpServer orchestrator;
    private MonolithDeployController deploy;
    private ProjectCommandController projects;

    @BeforeEach
    void setUp() throws Exception {
        archives = new co.istad.workspace.application.service.ProjectSourceArchives(home.resolve("sources"), "https://a8s.test",
                new co.istad.workspace.application.service.SettingsEncryptor("", home.resolve("key")));
        orchestrator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        orchestrator.createContext("/", exchange -> {
            sent = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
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
        when(createProject.createProject(any())).thenAnswer(call -> ProjectAggregate.builder().id(projectId).userUuid(ownerId)
                .name("shop").repoUrl(call.<CreateProjectUseCase.CreateProjectCommand>getArgument(0).repoUrl()).build());
        PlanEntitlementGuard plan = mock(PlanEntitlementGuard.class);
        when(plan.getLimit(any(), anyString(), anyInt())).thenReturn(0);
        WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
        when(guard.findDeploymentRefusal(any(), any(), any())).thenReturn(Optional.empty());

        MonolithBuildStarter starter = new MonolithBuildStarter(updateStatus, new ObjectMapper(), archives);
        ReflectionTestUtils.setField(starter, "orchestratorServiceUrl", url);
        ReflectionTestUtils.setField(starter, "defaultPlatformDomain", "seang.shop");
        deploy = new MonolithDeployController(createProject, getProject, getWorkspace, null, plan, guard, repository,
                mock(ProjectDeploySettingsService.class), starter, archives);
        projects = new ProjectCommandController(null, null, null, null, updateStatus, getProject, null, null, archives);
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
        return deploy(repoUrl, "shop");
    }

    private ResponseEntity<Map<String, Object>> deploy(String repoUrl, String name) {
        return deploy.deployMonolith(new MonolithDeployController.DeployMonolithRequest(ownerId.toString(), workspaceId, name,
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
                "https://github.com@evil.test/x/shop", "https://github.com.evil.test/x/shop", "file:///etc", "--upload-pack=touch", "", "zip+https://evil.test/x", "git@github.com:x/shop.git")) {
            assertEquals(400, deploy(repoUrl).getStatusCode().value(), repoUrl);
        }
        verify(createProject, never()).createProject(any());
        for (String repoUrl : List.of("https://github.com/x/shop", "https://GitLab.com/x/y/shop.git")) {
            assertEquals(202, deploy(repoUrl).getStatusCode().value(), repoUrl);
        }
    }

    private ResponseEntity<Map<String, Object>> upload(String... files) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (String file : files) {
                zip.putNextEntry(new java.util.zip.ZipEntry(file));
                zip.write(1);
            }
        }
        // The address in the request must not count, or it would get around the check of the sites
        return deploy.deployZip(new MonolithDeployController.DeployMonolithRequest(ownerId.toString(), workspaceId, "shop",
                "http://10.0.0.5/x", null, "main", "web", null, 3000, UUID.randomUUID().toString(), null, null,
                false, null, null, null, null),
                new org.springframework.mock.web.MockMultipartFile("zipFile", "C:\\code\\shop.zip", "application/zip", bytes.toByteArray()), null, admin);
    }

    @Test
    void anUploadedProjectIsBuiltFromItsFile() throws Exception {
        assertEquals(202, upload("shop/package.json").getStatusCode().value());

        var command = org.mockito.ArgumentCaptor.forClass(CreateProjectUseCase.CreateProjectCommand.class);
        verify(createProject).createProject(command.capture());
        assertEquals("", command.getValue().repoUrl());
        assertEquals("ZIP", command.getValue().repoProvider());
        assertEquals("shop.zip", command.getValue().repoFullName());
        String source = new ObjectMapper().readTree(sent).get("repoUrl").asText();
        assertTrue(source.startsWith("zip+https://a8s.test/api/v1/project-sources/"), source);
        assertTrue(archives.find(source.substring(source.lastIndexOf('/') + 1)).isPresent());
        assertEquals("web", new ObjectMapper().readTree(sent).get("rootDirectory").asText());
    }

    @Test
    void theFormOfTheWebsiteIsUnderstood() throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("index.html"));
        }
        // A browser gives the part with the settings a file name as well
        var request = new org.springframework.mock.web.MockMultipartFile("request", "blob", "application/json", ("""
                {"userId":"%s","workspaceId":"%s","projectName":"shop","sourceType":"ZIP_FILE","rootDirectory":"web",
                 "targetClusterId":"%s","envVars":[{"name":"A","value":"1","secret":false}],"architectureType":"monolithic"}
                """.formatted(ownerId, workspaceId, UUID.randomUUID())).getBytes(StandardCharsets.UTF_8));
        var file = new org.springframework.mock.web.MockMultipartFile("zipFile", "shop.zip", "application/octet-stream", bytes.toByteArray());

        org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(deploy).build()
                .perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .multipart("/api/v1/projects/monolithic/deploy-zip").file(request).file(file).principal(admin))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted());

        assertEquals("web", new ObjectMapper().readTree(sent).get("rootDirectory").asText());
        assertTrue(new ObjectMapper().readTree(sent).get("envJson").asText().contains("\"A\""));
    }

    @Test
    void uploadingAgainUpdatesTheSameApp() throws Exception {
        givenExisting("shop", "", "DEPLOYED");
        assertEquals(202, upload("package.json").getStatusCode().value());
        assertTrue(archives.exists(projectId));
        // Not for an app that comes from Git
        givenExisting("shop", "https://github.com/x/shop", "FAILED");
        assertEquals(409, upload("package.json").getStatusCode().value());
        verify(createProject, never()).createProject(any());
    }

    @Test
    void aBadFileLeavesNothingBehind() throws Exception {
        ResponseEntity<Map<String, Object>> response = upload("../evil.sh");
        assertEquals(400, response.getStatusCode().value());
        assertTrue(response.getBody().get("message").toString().contains("outside of the project"));
        verify(createProject, never()).createProject(any());
        assertEquals("", sent);
    }

    @Test
    void newProjectsNeedANameForTheirAddress() {
        for (String name : List.of("Python Flask", "Shop", "a-name-that-is-longer-than-thirty-two")) {
            ResponseEntity<Map<String, Object>> response = deploy("https://github.com/x/shop", name);
            assertEquals(400, response.getStatusCode().value());
            assertTrue(response.getBody().get("message").toString().contains("1 to 32"));
        }
        verify(createProject, never()).createProject(any());
        // An older project with such a name can still be deployed again
        givenExisting("Python Flask", "https://github.com/x/shop", "FAILED");
        assertEquals(202, deploy("https://github.com/x/shop", "Python Flask").getStatusCode().value());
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

        assertEquals("FAILED", projects.getProjectReleases(projectId, null, admin).getBody().get(0).get("status"));

        verify(updateStatus).updateProjectStatus(projectId, "FAILED", null);
    }

    @Test
    void aRunningAppStaysDeployedWhenItsNextBuildFails() {
        reply = "{\"runs\":[{\"pipelineId\":\"2\",\"status\":\"FAILED\"},{\"pipelineId\":\"1\",\"status\":\"SUCCESS\"}]}";
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(project("DEPLOYED")));

        projects.getProjectReleases(projectId, null, admin);

        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());
    }

    @Test
    void nobodyElseSeesTheReleases() {
        reply = "{\"runs\":[{\"pipelineId\":\"1\",\"status\":\"SUCCESS\"}]}";
        when(getProject.getProjectById(projectId)).thenReturn(Optional.of(project("FAILED")));

        ResponseEntity<List<Map<String, Object>>> stranger = projects.getProjectReleases(projectId, null,
                new org.springframework.security.authentication.TestingAuthenticationToken("stranger", "n/a"));

        assertEquals(403, stranger.getStatusCode().value());
        assertEquals(404, projects.getProjectReleases(UUID.randomUUID(), null, admin).getStatusCode().value());
        // Reading also corrects the status of the project, which a stranger must not start either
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
        projects.getProjectReleases(projectId, null, admin);
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());

        reply = "{\"runs\":[{\"pipelineId\":\"9\",\"buildNumber\":9,\"status\":\"FAILED\",\"updatedAt\":\"2026-12-29T16:30:00Z\"}]}";
        projects.getProjectReleases(projectId, null, admin);
        verify(updateStatus).updateProjectStatus(projectId, "FAILED", null);
    }

    @Test
    void aFailedProjectIsDeployingAgainWhileItsNewestBuildRuns() {
        givenDeployingSince("FAILED", "2026-12-29T16:26:24Z");
        reply = "{\"runs\":[{\"pipelineId\":\"9\",\"buildNumber\":9,\"status\":\"RUNNING\"},{\"pipelineId\":\"8\",\"status\":\"FAILED\"}]}";

        List<Map<String, Object>> builds = projects.getProjectReleases(projectId, null, admin).getBody();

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
        projects.getProjectReleases(projectId, null, admin);
        verify(updateStatus, never()).updateProjectStatus(any(), any(), any());
    }

    private ProjectAggregate project(String projectStatus) {
        return ProjectAggregate.builder().id(projectId).workspaceId(workspaceId).userUuid(ownerId).name("shop")
                .architectureType("MONOLITHIC").status(projectStatus).deployUrl("https://shop.example").appPort(3000).build();
    }
}

package co.istad.workspace.application.service;

import co.istad.workspace.application.service.ProjectDeploySettings.EnvVar;
import co.istad.workspace.application.service.ProjectDiagnosisService.Diagnosis;
import co.istad.workspace.application.service.ProjectRuntimeService.Pod;
import co.istad.workspace.application.service.ProjectRuntimeService.Runtime;
import co.istad.workspace.application.service.ProjectRuntimeService.State;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** From the newest deployment to the answer: which log is read, and when nothing is said. */
class ProjectDiagnosisServiceTest {

    private final ProjectAggregate project = ProjectAggregate.builder().id(UUID.randomUUID()).name("shop").build();
    private final ProjectRuntimeService runtime = mock(ProjectRuntimeService.class);
    private final ProjectDeploySettingsService settings = mock(ProjectDeploySettingsService.class);
    private final ProjectDiagnosisService service = new ProjectDiagnosisService(new KnownProblems(), runtime, settings);
    private final List<String> asked = new ArrayList<>();
    private String run = "{\"pipelineId\":\"r9\",\"status\":\"FAILED\",\"buildNumber\":9}";
    private String log = "";
    private HttpServer orchestrator;

    @BeforeEach
    void setUp() throws Exception {
        orchestrator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        orchestrator.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            asked.add(path + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = (path.endsWith("/log") ? new ObjectMapper().writeValueAsString(Map.of("text", log)) : "{\"runs\":[" + run + "]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        orchestrator.start();
        ReflectionTestUtils.setField(service, "orchestratorServiceUrl", "http://127.0.0.1:" + orchestrator.getAddress().getPort() + "/");
        when(settings.find(project.getId())).thenReturn(Optional.of(ProjectDeploySettings.UNKNOWN.withEnvVars(
                List.of(new EnvVar("TOKEN", "my-own-secret", true), new EnvVar("COLOR", "blue", false)))));
        appIs(State.NONE, "", null);
    }

    @AfterEach
    void tearDown() {
        orchestrator.stop(0);
    }

    private void appIs(State state, String reason, Integer exitCode, Pod... pods) {
        when(runtime.read(eq(project), any(String.class), any())).thenReturn(new Runtime(state, reason, exitCode, 0, List.of(pods)));
    }

    private static Pod pod(String name, boolean ready, long secondsOld) {
        return new Pod(name, ready, "Running", "", null, 0, Instant.now().minusSeconds(secondsOld).toString());
    }

    private void appWrites(String text) {
        when(runtime.readLog(eq(project), any(), eq("new"), anyInt(), any())).thenReturn(Map.of("logs", text, "error", ""));
    }

    private Optional<Diagnosis> diagnose() {
        return service.diagnose(project, "ws-seang", null, "Bearer me");
    }

    @Test
    void aFailedBuildIsExplainedFromItsLog() {
        log = "#9 1.0 ERROR: No matching distribution found for blue-my-own-secret==1";
        appIs(State.RUNNING, "", null, pod("old", true, 9_000));

        Diagnosis found = diagnose().orElseThrow();

        assertEquals("build", found.source());
        assertEquals(9, found.buildNumber());
        assertTrue(found.stillOnline());
        assertEquals("python-package", found.problem().id());
        assertEquals(List.of("blue-***==1"), found.problem().values());
        assertEquals(List.of("/api/v1/pipelines/project/" + project.getId() + " Bearer me", "/api/v1/pipelines/r9/log Bearer me"), asked);
    }

    @Test
    void aDeploymentThatNeverStartedIsNotTheFaultOfTheProject() {
        run = "{\"pipelineId\":\"r9\",\"status\":\"FAILED\",\"errorMessage\":\"http://jenkins.internal refused\"}";
        Diagnosis found = diagnose().orElseThrow();
        assertEquals("platform", found.problem().owner());
        assertEquals("", found.problem().evidence());
    }

    @Test
    void aCrashingAppIsExplainedFromItsOwnLog() {
        run = "{\"pipelineId\":\"r9\",\"status\":\"SUCCESS\",\"buildNumber\":9}";
        appWrites("KeyError: 'STRIPE_KEY'");
        appIs(State.UPDATE_FAILING, "CrashLoopBackOff", 1, pod("new", false, 20), pod("old", true, 9_000));

        Diagnosis found = diagnose().orElseThrow();
        assertEquals("app", found.source());
        assertTrue(found.stillOnline());
        assertEquals("variable", found.problem().id());

        appWrites("bye");
        assertEquals(List.of("1"), diagnose().orElseThrow().problem().values());
    }

    @Test
    void anAppThatNeverAnswersIsExplainedToo() {
        run = "{\"pipelineId\":\"r9\",\"status\":\"SUCCESS\",\"buildNumber\":9}";
        appWrites("production.ERROR: No application encryption key has been specified.");
        appIs(State.STARTING, "", null, pod("new", false, 300));
        assertEquals("laravel-key", diagnose().orElseThrow().problem().id());

        appWrites("Loading a big model");
        assertEquals("not-ready", diagnose().orElseThrow().problem().id());

        appIs(State.STARTING, "", null, pod("new", false, 20));
        assertTrue(diagnose().isEmpty());
    }

    @Test
    void anEarlierBuildIsExplainedWithoutTheAppOfToday() {
        UUID failed = UUID.randomUUID();
        UUID good = UUID.randomUUID();
        run = "{\"pipelineId\":\"r9\",\"status\":\"SUCCESS\",\"buildNumber\":9},{\"pipelineId\":\"" + failed
                + "\",\"status\":\"FAILED\",\"buildNumber\":8},{\"pipelineId\":\"" + good + "\",\"status\":\"SUCCESS\",\"buildNumber\":7}";
        log = "15:42:31.886 ERROR Error during SonarScanner Engine execution";
        appIs(State.CRASHING, "CrashLoopBackOff", 1, pod("new", false, 20), pod("old", true, 9_000));

        Diagnosis found = service.diagnose(project, "ws-seang", failed, "Bearer me").orElseThrow();

        assertEquals(8, found.buildNumber());
        assertEquals("code-check", found.problem().id());
        assertFalse(found.stillOnline());
        assertEquals("/api/v1/pipelines/" + failed + "/log Bearer me", asked.getLast());
        assertTrue(service.diagnose(project, "ws-seang", good, "Bearer me").isEmpty());
        assertTrue(service.diagnose(project, "ws-seang", UUID.randomUUID(), "Bearer me").isEmpty());
    }

    @Test
    void nothingIsSaidWithoutAProblem() {
        run = "{\"pipelineId\":\"r9\",\"status\":\"RUNNING\",\"buildNumber\":9}";
        assertTrue(diagnose().isEmpty());
        run = "{\"pipelineId\":\"r9\",\"status\":\"CANCELED\",\"buildNumber\":9}";
        assertTrue(diagnose().isEmpty());
        run = "{\"pipelineId\":\"r9\",\"status\":\"SUCCESS\",\"buildNumber\":9}";
        for (State state : new State[]{State.NONE, State.UNKNOWN}) {
            appIs(state, "", null);
            assertTrue(diagnose().isEmpty());
        }
        appIs(State.RUNNING, "", null, pod("new", true, 900));
        assertTrue(diagnose().isEmpty());
        run = "";
        assertTrue(diagnose().isEmpty());
        run = "{\"pipelineId\":\"r9\",\"status\":\"FAILED\",\"buildNumber\":9}";
        assertTrue(diagnose().isEmpty(), "Jenkins does not have the log any more");
        orchestrator.stop(0);
        assertFalse(diagnose().isPresent());
    }
}

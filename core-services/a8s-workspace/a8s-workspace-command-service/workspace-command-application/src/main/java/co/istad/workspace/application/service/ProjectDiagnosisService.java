package co.istad.workspace.application.service;

import co.istad.workspace.application.service.KnownProblems.Problem;
import co.istad.workspace.application.service.ProjectRuntimeService.Pod;
import co.istad.workspace.application.service.ProjectRuntimeService.Runtime;
import co.istad.workspace.application.service.ProjectRuntimeService.State;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Says what went wrong with a deployment of a single-app project, from the logs of its build and of the app. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectDiagnosisService {

    /**
     * @param source      where the problem was found: build or app
     * @param stillOnline whether visitors still get the previous version
     */
    public record Diagnosis(String source, Integer buildNumber, boolean stillOnline, Problem problem) {}

    /** Most apps answer sooner. Before that, a missing answer says nothing. */
    private static final Duration TIME_TO_START = Duration.ofSeconds(90);
    private static final int APP_LOG_LINES = 1_000;

    private final KnownProblems knownProblems;
    private final ProjectRuntimeService runtimeService;
    private final ProjectDeploySettingsService settingsService;
    private final RestTemplate restTemplate = createRestTemplate();

    @Value("${a8s.orchestrator.base-url:http://localhost:20266}")
    private String orchestratorServiceUrl = "http://localhost:20266";

    private static RestTemplate createRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(20_000);
        return new RestTemplate(factory);
    }

    /**
     * Empty while nothing is wrong, while a build runs, and when nobody could be asked.
     *
     * @param deployment the one to look at; null for the newest. Of an earlier one only the build can be explained,
     *                   because the app that runs now is not its own.
     */
    public Optional<Diagnosis> diagnose(ProjectAggregate project, String namespace, UUID deployment, String authHeader) {
        List<Map<?, ?>> runs = findRuns(project, authHeader);
        if (runs.isEmpty()) {
            return Optional.empty();
        }
        Map<?, ?> run = deployment == null ? runs.getFirst() : runs.stream()
                .filter(entry -> deployment.toString().equals(String.valueOf(entry.get("pipelineId")))).findFirst().orElse(null);
        if (run == null) {
            return Optional.empty();
        }
        boolean newest = run == runs.getFirst();
        Integer build = run.get("buildNumber") instanceof Number number ? number.intValue() : null;
        return switch (String.valueOf(run.get("status"))) {
            case "FAILED" -> diagnoseBuild(project, newest ? namespace : null, build, String.valueOf(run.get("pipelineId")), authHeader);
            case "SUCCESS" -> newest ? diagnoseApp(project, namespace, build, authHeader) : Optional.empty();
            default -> Optional.empty();
        };
    }

    /** @param namespace null when it does not matter whether an app is online */
    private Optional<Diagnosis> diagnoseBuild(ProjectAggregate project, String namespace, Integer build, String pipelineId, String authHeader) {
        boolean online = namespace != null && runtimeService.read(project, namespace, authHeader).pods().stream().anyMatch(Pod::ready);
        if (build == null) {
            return Optional.of(new Diagnosis("build", null, online, new Problem("not-started", "The build server did not start this deployment.",
                    List.of(), List.of("This is not a mistake in your project.", "Click Redeploy. If it happens again, tell the A8S team."),
                    "platform", "redeploy", "")));
        }
        String log = readBuildLog(pipelineId, authHeader);
        return StringUtils.hasText(log)
                ? Optional.of(new Diagnosis("build", build, online, knownProblems.inBuild(log, secretsOf(project))))
                : Optional.empty();
    }

    private Optional<Diagnosis> diagnoseApp(ProjectAggregate project, String namespace, Integer build, String authHeader) {
        Runtime runtime = runtimeService.read(project, namespace, authHeader);
        boolean broken = runtime.state() == State.CRASHING || runtime.state() == State.UPDATE_FAILING;
        if (!broken && !(runtime.state() == State.STARTING && isLate(runtime.pods().getFirst()))) {
            return Optional.empty();
        }
        String log = String.valueOf(runtimeService.readLog(project, namespace, runtime.pods().getFirst().name(), APP_LOG_LINES, authHeader).get("logs"));
        List<String> secrets = secretsOf(project);
        Problem problem = knownProblems.inApp(log, runtime.reason(), secrets).orElseGet(() -> unknown(runtime, broken, knownProblems.lastErrorOf(log, secrets)));
        return Optional.of(new Diagnosis("app", build, runtime.pods().stream().anyMatch(Pod::ready), problem));
    }

    private static Problem unknown(Runtime runtime, boolean broken, String evidence) {
        List<String> steps = List.of("Open the App log and look for the first error after the start.", "Often a variable or the database is missing.");
        if (!broken) {
            return new Problem("not-ready", "The app was started, but it does not answer yet.", List.of(), steps, "unknown", null, evidence);
        }
        return runtime.exitCode() == null
                ? new Problem("unknown-crash", "The app stops shortly after it starts.", List.of(), steps, "unknown", null, evidence)
                : new Problem("unknown-crash", "The app stops by itself with exit code {0}.", List.of(String.valueOf(runtime.exitCode())),
                steps, "unknown", null, evidence);
    }

    private static boolean isLate(Pod pod) {
        try {
            return Instant.parse(pod.createdAt()).isBefore(Instant.now().minus(TIME_TO_START));
        } catch (DateTimeParseException ex) {
            return false;
        }
    }

    /** Apps like to repeat their settings in an error, and secret ones must not leave the log. */
    private List<String> secretsOf(ProjectAggregate project) {
        return settingsService.find(project.getId()).map(ProjectDeploySettings::envVars).orElse(List.of()).stream()
                .filter(entry -> Boolean.TRUE.equals(entry.secret()))
                .map(ProjectDeploySettings.EnvVar::value)
                .toList();
    }

    /** The newest one is the first. */
    private List<Map<?, ?>> findRuns(ProjectAggregate project, String authHeader) {
        Map<?, ?> history = get("/api/v1/pipelines/project/" + project.getId(), authHeader);
        List<Map<?, ?>> found = new ArrayList<>();
        if (history != null && history.get("runs") instanceof List<?> runs) {
            runs.forEach(run -> {
                if (run instanceof Map<?, ?> entry) {
                    found.add(entry);
                }
            });
        }
        return found;
    }

    private String readBuildLog(String pipelineId, String authHeader) {
        Map<?, ?> answer = get("/api/v1/pipelines/" + pipelineId + "/log", authHeader);
        return answer != null && answer.get("text") != null ? answer.get("text").toString() : "";
    }

    private Map<?, ?> get(String path, String authHeader) {
        HttpHeaders headers = new HttpHeaders();
        if (StringUtils.hasText(authHeader)) {
            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
        }
        try {
            return restTemplate.exchange(orchestratorServiceUrl.replaceAll("/+$", "") + path, HttpMethod.GET,
                    new HttpEntity<>(headers), Map.class).getBody();
        } catch (RuntimeException ex) {
            log.warn("Could not read {}: {}", path, ex.getMessage());
            return null;
        }
    }
}

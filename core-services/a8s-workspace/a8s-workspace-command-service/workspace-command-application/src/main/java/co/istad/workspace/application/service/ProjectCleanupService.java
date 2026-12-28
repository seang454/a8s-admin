package co.istad.workspace.application.service;

import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Starts the removal of a project's workloads from GitOps and the cluster.
 * Call it before deleting the project record: afterwards nothing is left to retry from.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectCleanupService {

    private final GetWorkspaceUseCase getWorkspaceUseCase;
    private final GetProjectUseCase getProjectUseCase;

    @Value("${orchestrator.service-url:http://localhost:20266}")
    private String orchestratorServiceUrl = "http://localhost:20266";

    private final RestTemplate restTemplate = createRestTemplate();

    /**
     * @param started false when there is nothing to clean up: this installation has no Jenkins, or the app is kept
     * @param appKept true when another project uses the same name, so the running app is (also) that project's
     */
    public record CleanupResult(boolean started, boolean appKept, String message) {}

    public static class CleanupNotStartedException extends RuntimeException {
        public CleanupNotStartedException(Throwable cause) {
            super("The project was not deleted because its cleanup could not be started. "
                    + "The build server may be unavailable. Please try again in a few minutes.", cause);
        }
    }

    public CleanupResult start(ProjectAggregate project, String authHeader) {
        if (project.getWorkspaceId() != null && !ProjectNames.sharing(
                getProjectUseCase.getProjectsByWorkspaceId(project.getWorkspaceId()), project.getName(), project.getId()).isEmpty()) {
            log.warn("Kept the app of deleted project '{}' ({}): another project uses the same name", project.getName(), project.getId());
            return new CleanupResult(false, true, "The app keeps running, because another project uses the same name.");
        }

        boolean microservices = project.getArchitectureType() != null
                && project.getArchitectureType().toUpperCase(Locale.ROOT).contains("MICROSERVICE");

        // These must match what the deploy sent: they locate the project in the GitOps repository.
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.getId());
        body.put("userId", project.getUserUuid() != null ? project.getUserUuid().toString() : "");
        body.put("workspaceId", resolveNamespace(project));
        body.put("projectName", project.getName());
        body.put("gitopsBranch", microservices ? "master" : "main");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (StringUtils.hasText(authHeader)) {
            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
        }

        String url = orchestratorServiceUrl.replaceAll("/+$", "")
                + "/api/v1/pipelines/" + (microservices ? "microservices" : "monolithic") + "/destroy";
        Map<?, ?> response;
        try {
            response = restTemplate.postForObject(url, new HttpEntity<>(body, headers), Map.class);
        } catch (Exception ex) {
            log.error("Could not start cleanup of project '{}' ({}): {}", project.getName(), project.getId(), ex.getMessage());
            throw new CleanupNotStartedException(ex);
        }

        boolean started = response != null && Boolean.TRUE.equals(response.get("triggered"));
        String message = response != null && response.get("message") != null ? response.get("message").toString() : "";
        if (started) {
            log.info("Started cleanup of project '{}' ({})", project.getName(), project.getId());
        } else {
            log.warn("No cleanup was started for project '{}' ({}): {}", project.getName(), project.getId(), message);
        }
        return new CleanupResult(started, false, message);
    }

    private String resolveNamespace(ProjectAggregate project) {
        if (project.getWorkspaceId() == null) {
            return "";
        }
        return getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId())
                .map(workspace -> StringUtils.hasText(workspace.getNamespace())
                        ? workspace.getNamespace().trim()
                        : workspace.getId().toString())
                .orElse(project.getWorkspaceId().toString());
    }

    private static RestTemplate createRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(60_000);
        return new RestTemplate(factory);
    }
}

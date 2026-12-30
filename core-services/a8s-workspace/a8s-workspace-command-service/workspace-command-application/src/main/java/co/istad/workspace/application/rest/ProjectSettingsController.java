package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.service.ProjectDeploySettings;
import co.istad.workspace.application.service.ProjectDeploySettings.EnvVar;
import co.istad.workspace.application.service.ProjectDeploySettingsService;
import co.istad.workspace.application.service.ProjectSourceArchives;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** The saved settings of a single-app project, and deploying it again with them. */
@RestController
@RequestMapping({"/api/v1/projects", "/api/v1/projects/live", "/api/v1/projects/monolithic"})
@RequiredArgsConstructor
@Slf4j
public class ProjectSettingsController {

    private static final int MAX_ENV_VARS = 200;
    private static final int MAX_ENV_CHARACTERS = 100_000;
    /** What the orchestrator records when a project was deployed to the platform's default cluster. */
    private static final UUID DEFAULT_CLUSTER = UUID.nameUUIDFromBytes("a8s-default-cluster".getBytes());

    private final GetProjectUseCase getProjectUseCase;
    private final GetWorkspaceUseCase getWorkspaceUseCase;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final ProjectDeploySettingsService settingsService;
    private final MonolithBuildStarter buildStarter;
    private final ProjectSourceArchives archives;
    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${a8s.orchestrator.base-url:http://localhost:20266}")
    private String orchestratorServiceUrl;

    public record EnvironmentRequest(List<EnvVar> envVars) {}

    /** @param clusterId null when there was no deployment yet */
    private record LastDeployment(UUID clusterId, boolean active) {}

    @GetMapping("/{id}/environment")
    public ResponseEntity<Map<String, Object>> getEnvironment(@PathVariable UUID id, Authentication authentication) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        Optional<ResponseEntity<Map<String, Object>>> refusal = refuse(project, authentication);
        return refusal.orElseGet(() -> environment(id, settingsService.find(id).orElse(ProjectDeploySettings.UNKNOWN)));
    }

    @PutMapping("/{id}/environment")
    public ResponseEntity<Map<String, Object>> saveEnvironment(
            @PathVariable UUID id,
            @RequestBody EnvironmentRequest request,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        Optional<ResponseEntity<Map<String, Object>>> refusal = refuse(project, authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        List<EnvVar> requested = request.envVars() != null
                ? request.envVars().stream().filter(Objects::nonNull).toList()
                : List.of();
        for (EnvVar entry : requested) {
            if (!entry.name().matches("[A-Za-z_][A-Za-z0-9_]*")) {
                return answer(HttpStatus.BAD_REQUEST, "Environment variable names must start with a letter or underscore "
                        + "and use only letters, numbers, and underscores.");
            }
        }
        List<EnvVar> envVars = ProjectDeploySettings.merge(List.of(), requested);
        if (envVars.size() > MAX_ENV_VARS
                || envVars.stream().mapToInt(entry -> entry.name().length() + entry.value().length()).sum() > MAX_ENV_CHARACTERS) {
            return answer(HttpStatus.BAD_REQUEST, "These are too many environment variables for one project.");
        }

        ProjectDeploySettings settings = settingsService.find(id).orElse(ProjectDeploySettings.UNKNOWN).withEnvVars(envVars);
        settingsService.save(id, settings);
        return environment(id, settings);
    }

    @PostMapping({"/{id}/sync", "/{id}/redeploy"})
    public ResponseEntity<Map<String, Object>> redeploy(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        Optional<ResponseEntity<Map<String, Object>>> refusal = refuse(project, authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        if (!StringUtils.hasText(project.getRepoUrl()) && !archives.exists(id)) {
            return answer(HttpStatus.CONFLICT, "This project has no Git repository or ZIP file to build from. Deploy it from the New project page.");
        }
        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).orElse(null);
        if (workspace == null) {
            return answer(HttpStatus.CONFLICT, "Workspace not found.");
        }

        LastDeployment last;
        try {
            last = findLastDeployment(id, authHeader);
        } catch (Exception ex) {
            log.error("Could not read the deployments of project {}: {}", id, ex.getMessage());
            return answer(HttpStatus.SERVICE_UNAVAILABLE, "The redeploy could not be started. Please try again in a few minutes.");
        }
        if (last.active()) {
            return answer(HttpStatus.CONFLICT, "This project is already being deployed. Wait until that has finished.");
        }

        ProjectDeploySettings settings = settingsService.find(id).orElse(ProjectDeploySettings.UNKNOWN);
        if (settings.targetClusterId() == null) {
            // Deployed before settings were kept. Guessing a cluster could install the app a second time somewhere else.
            if (last.clusterId() == null) {
                return answer(HttpStatus.CONFLICT, "This project was never deployed. Deploy it from the New project page.");
            }
            settings = settings.withTargetClusterId(DEFAULT_CLUSTER.equals(last.clusterId()) ? "" : last.clusterId().toString());
        }
        Optional<String> deploymentRefusal = workspaceOwnershipGuard.findDeploymentRefusal(
                MonolithBuildStarter.namespaceOf(workspace), settings.targetClusterId(), authentication);
        if (deploymentRefusal.isPresent()) {
            return answer(HttpStatus.FORBIDDEN, deploymentRefusal.get());
        }
        return buildStarter.start(project, workspace, settings, authHeader);
    }

    /** The same as a redeploy, asked for by a push to the repository. Its signature was checked instead of a login. */
    ResponseEntity<Map<String, Object>> redeployAfterPush(ProjectAggregate project, String ref, String internalKey) {
        if (!StringUtils.hasText(project.getRepoUrl())) {
            return answer(HttpStatus.CONFLICT, "This project was uploaded as a ZIP file, so a push cannot redeploy it.");
        }
        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).orElse(null);
        if (workspace == null) {
            return answer(HttpStatus.CONFLICT, "Workspace not found.");
        }
        ProjectDeploySettings settings = settingsService.find(project.getId()).orElse(ProjectDeploySettings.UNKNOWN);
        if (settings.targetClusterId() == null) {
            return answer(HttpStatus.CONFLICT, "The cluster of this project is not known yet. Click Redeploy once.");
        }
        return buildStarter.startAfterPush(project, workspace, settings, ref, internalKey);
    }

    /** @param releaseId the earlier deployment that goes online again, with the settings the app has now */
    @PostMapping("/{id}/releases/{releaseId}/rollback")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> rollback(
            @PathVariable UUID id,
            @PathVariable UUID releaseId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        Optional<ResponseEntity<Map<String, Object>>> refusal = refuse(project, authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).orElse(null);
        if (workspace == null) {
            return answer(HttpStatus.CONFLICT, "Workspace not found.");
        }
        try {
            // A build that ends later would put its own version online again
            if (findLastDeployment(id, authHeader).active()) {
                return answer(HttpStatus.CONFLICT, "This project is already being deployed. Wait until that has finished.");
            }
            HttpHeaders headers = new HttpHeaders();
            if (StringUtils.hasText(authHeader)) {
                headers.set(HttpHeaders.AUTHORIZATION, authHeader);
            }
            Map<String, Object> request = Map.of(
                    "projectId", id,
                    "pipelineId", releaseId,
                    "userId", project.getUserUuid().toString(),
                    "workspaceId", MonolithBuildStarter.namespaceOf(workspace),
                    "projectName", project.getName());
            ResponseEntity<Map> started = restTemplate.exchange(
                    orchestratorServiceUrl.replaceAll("/+$", "") + "/api/v1/pipelines/monolithic/rollback",
                    HttpMethod.POST, new HttpEntity<>(request, headers), Map.class);
            return ResponseEntity.status(started.getStatusCode()).body(started.getBody());
        } catch (org.springframework.web.client.HttpClientErrorException ex) {
            Map<String, Object> reason = null;
            try {
                reason = ex.getResponseBodyAs(Map.class);
            } catch (RuntimeException unreadable) {
                log.debug("The refused rollback of project {} has no readable reason", id);
            }
            return reason != null && reason.get("message") != null
                    ? ResponseEntity.status(ex.getStatusCode()).body(reason)
                    : answer(HttpStatus.CONFLICT, "This version cannot be put online again.");
        } catch (Exception ex) {
            log.error("Could not start the rollback of project {}: {}", id, ex.getMessage());
            return answer(HttpStatus.SERVICE_UNAVAILABLE, "The rollback could not be started. Please try again in a few minutes.");
        }
    }

    private LastDeployment findLastDeployment(UUID projectId, String authHeader) {
        HttpHeaders headers = new HttpHeaders();
        if (StringUtils.hasText(authHeader)) {
            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
        }
        Map<?, ?> body = restTemplate.exchange(
                orchestratorServiceUrl.replaceAll("/+$", "") + "/api/v1/pipelines/project/" + projectId,
                HttpMethod.GET, new HttpEntity<>(headers), Map.class).getBody();
        if (body == null || !(body.get("runs") instanceof List<?> runs)
                || runs.isEmpty() || !(runs.getFirst() instanceof Map<?, ?> newest)) {
            return new LastDeployment(null, false);
        }
        String status = String.valueOf(newest.get("status"));
        return new LastDeployment(
                newest.get("clusterId") != null ? UUID.fromString(newest.get("clusterId").toString()) : null,
                "RUNNING".equals(status) || "PENDING".equals(status));
    }

    private static Optional<ResponseEntity<Map<String, Object>>> refuse(ProjectAggregate project, Authentication authentication) {
        if (project == null) {
            return Optional.of(answer(HttpStatus.NOT_FOUND, "Project not found."));
        }
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return Optional.of(answer(HttpStatus.FORBIDDEN, "You do not have access to this project."));
        }
        if (project.getArchitectureType() != null && project.getArchitectureType().toUpperCase(Locale.ROOT).contains("MICROSERVICE")) {
            return Optional.of(answer(HttpStatus.CONFLICT, "Each service of a microservices project has its own settings."));
        }
        return Optional.empty();
    }

    private static ResponseEntity<Map<String, Object>> environment(UUID projectId, ProjectDeploySettings settings) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", projectId.toString());
        body.put("envCount", settings.envVars().size());
        body.put("envVars", settings.envVars());
        return ResponseEntity.ok(body);
    }

    private static ResponseEntity<Map<String, Object>> answer(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}

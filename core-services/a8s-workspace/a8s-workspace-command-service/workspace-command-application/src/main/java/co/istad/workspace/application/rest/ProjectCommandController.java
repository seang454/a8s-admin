package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.dto.CreateProjectRequest;
import co.istad.workspace.application.dto.ProjectResponse;
import co.istad.workspace.application.service.ProjectCleanupService;
import co.istad.workspace.application.service.ProjectDeploySettingsService;
import co.istad.workspace.application.service.ProjectSourceArchives;
import co.istad.workspace.application.service.ProjectNames;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.service.port.input.CreateProjectUseCase;
import co.istad.workspace.service.port.input.DeleteProjectUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.UpdateProjectStatusUseCase;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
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

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/projects", "/api/v1/projects/live", "/api/v1/projects/monolithic"})
@RequiredArgsConstructor
public class ProjectCommandController {

    private final CreateProjectUseCase createProjectUseCase;
    private final DeleteProjectUseCase deleteProjectUseCase;
    private final ProjectCleanupService projectCleanupService;
    private final ProjectDeploySettingsService projectDeploySettingsService;
    private final UpdateProjectStatusUseCase updateProjectStatusUseCase;
    private final GetProjectUseCase getProjectUseCase;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final PlanEntitlementGuard planEntitlementGuard;
    private final ProjectSourceArchives archives;
    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${a8s.orchestrator.base-url:http://localhost:20266}")
    private String orchestratorServiceUrl;

    @Value("${a8s.security-scanner.base-url:http://localhost:20274}")
    private String securityScannerServiceUrl;

    @GetMapping
    public ResponseEntity<List<ProjectResponse>> getAllProjects(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "sort", required = false, defaultValue = "createdAt,desc") String sort,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size,
            Authentication authentication
    ) {
        Comparator<ProjectAggregate> comparator = "name,asc".equalsIgnoreCase(sort)
                ? Comparator.comparing(p -> p.getName() != null ? p.getName().toLowerCase() : "")
                : "createdAt,asc".equalsIgnoreCase(sort)
                ? Comparator.comparing(ProjectAggregate::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                : Comparator.comparing(ProjectAggregate::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()));

        List<ProjectAggregate> filtered = getProjectUseCase.getAllProjects()
                .stream()
                .filter(project -> TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication))
                .filter(project -> status == null || status.isBlank()
                        || (project.getStatus() != null && status.equalsIgnoreCase(project.getStatus())))
                .sorted(comparator)
                .toList();

        int total = filtered.size();
        List<ProjectResponse> responses = ((page != null && size != null && page >= 0 && size > 0)
                ? filtered.stream().skip((long) page * size).limit(size)
                : filtered.stream())
                .map(ProjectResponse::from)
                .toList();
        return ResponseEntity.ok()
                .header("X-Total-Count", String.valueOf(total))
                .body(responses);
    }

    @GetMapping("/me")
    public ResponseEntity<List<ProjectResponse>> getMyProjects(
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "sort", required = false, defaultValue = "createdAt,desc") String sort,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size,
            Authentication authentication
    ) {
        return getAllProjects(status, sort, page, size, authentication);
    }

    @PostMapping
    public ResponseEntity<?> createProject(
            @Valid @RequestBody CreateProjectRequest request,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessWorkspace(request.workspaceId(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String arch = request.architectureType() != null ? request.architectureType().trim().toUpperCase() : "MONOLITHIC";
        if (arch.contains("MICROSERVICE") && !planEntitlementGuard.hasFeature(authentication, "MICROSERVICE_ROUTING")) {
            return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                    "message", "Microservice deployments require the Pro or Premium plan. Upgrade your workspace to continue.",
                    "requiredPlan", "PRO"
            ));
        }
        List<ProjectAggregate> workspaceProjects = getProjectUseCase.getProjectsByWorkspaceId(request.workspaceId());
        if (!ProjectNames.sharing(workspaceProjects, request.name(), null).isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ProjectNames.TAKEN));
        }
        int maxProjects = planEntitlementGuard.getLimit(authentication, "maxProjects", 3);
        if (maxProjects > 0) {
            int currentCount = workspaceProjects.size();
            if (currentCount >= maxProjects) {
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                        "message", "Project limit reached for your plan (" + maxProjects + " projects). Upgrade your workspace to create more projects.",
                        "maxProjects", maxProjects
                ));
            }
        }
        UUID callerUserId = TenantSecurityUtils.resolveCallerUserId(authentication);
        UUID ownerUserUuid = (!TenantSecurityUtils.isAdmin(authentication) && callerUserId != null)
                ? callerUserId
                : request.userUuid();
        CreateProjectUseCase.CreateProjectCommand command = new CreateProjectUseCase.CreateProjectCommand(
                request.workspaceId(),
                ownerUserUuid,
                request.name(),
                request.architectureType(),
                request.repoUrl(),
                request.repoFullName(),
                request.repoProvider(),
                request.branch(),
                request.framework(),
                request.appPort(),
                request.autoDeployEnabled()
        );
        ProjectAggregate aggregate = createProjectUseCase.createProject(command);
        return ResponseEntity.status(HttpStatus.CREATED).body(ProjectResponse.from(aggregate));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ProjectResponse> getProjectById(@PathVariable UUID id, Authentication authentication) {
        return getProjectUseCase.getProjectById(id)
                .map(project -> {
                    if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ProjectResponse>build();
                    }
                    return ResponseEntity.ok(ProjectResponse.from(project));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/workspace/{workspaceId}")
    public ResponseEntity<List<ProjectResponse>> getProjectsByWorkspaceId(
            @PathVariable UUID workspaceId,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessWorkspace(workspaceId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        List<ProjectResponse> responses = getProjectUseCase.getProjectsByWorkspaceId(workspaceId)
                .stream()
                .map(ProjectResponse::from)
                .toList();
        return ResponseEntity.ok(responses);
    }

    @GetMapping("/{id}/releases")
    @SuppressWarnings("unchecked")
    public ResponseEntity<List<Map<String, Object>>> getProjectReleases(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        if (project == null) {
            return ResponseEntity.notFound().build();
        }
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String appName = project != null && StringUtils.hasText(project.getName()) ? project.getName() : "monolith-app";
        String defaultBranch = project != null && StringUtils.hasText(project.getBranch()) ? project.getBranch() : "main";
        String framework = project != null ? project.getFramework() : null;
        Integer appPort = project != null ? project.getAppPort() : 3000;
        String deployUrl = project != null ? project.getDeployUrl() : null;
        String repoUrl = project != null ? project.getRepoUrl() : null;
        String repoFullName = project != null ? project.getRepoFullName() : null;

        List<Map<String, Object>> releases = new ArrayList<>();
        try {
            String historyUrl = orchestratorServiceUrl.replaceAll("/+$", "") + "/api/v1/pipelines/project/" + id;
            HttpHeaders headers = new HttpHeaders();
            if (StringUtils.hasText(authHeader)) {
                headers.set(HttpHeaders.AUTHORIZATION, authHeader);
            }
            ResponseEntity<Map> resp = restTemplate.exchange(historyUrl, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
            if (resp.getStatusCode().is2xxSuccessful() && resp.getBody() != null) {
                Object runsObj = resp.getBody().get("runs");
                if (runsObj instanceof List<?> runsList) {
                    int total = runsList.size();
                    for (int i = 0; i < total; i++) {
                        Object item = runsList.get(i);
                        if (!(item instanceof Map<?, ?> run)) continue;
                        int versionNum = total - i;
                        Object runId = run.get("pipelineId") != null ? run.get("pipelineId") : run.get("id");
                        Object buildNumObj = run.get("buildNumber");
                        Object queueItemObj = run.get("queueItemId");
                        Object rollbackTo = run.get("rollbackTo");
                        String rawStatus = run.get("status") != null ? String.valueOf(run.get("status")) : "PENDING";
                        String mappedStatus = switch (rawStatus.toUpperCase()) {
                            case "SUCCESS" -> "DEPLOYED";
                            // Of an app "running" means that it is ready, and this one is still being built
                            case "RUNNING" -> "BUILDING";
                            default -> rawStatus.toUpperCase();
                        };
                        String created = run.get("createdAt") != null ? String.valueOf(run.get("createdAt")) : Instant.now().toString();
                        String updated = run.get("updatedAt") != null ? String.valueOf(run.get("updatedAt")) : created;
                        String runBranch = run.get("branch") != null && StringUtils.hasText(String.valueOf(run.get("branch")))
                                ? String.valueOf(run.get("branch"))
                                : defaultBranch;

                        // Backfill project status & deployUrl when latest Jenkins build already succeeded
                        if (i == 0 && project != null && "DEPLOYED".equals(mappedStatus)) {
                            String effectiveUrl = deployUrl;
                            if (!StringUtils.hasText(effectiveUrl) && run.get("clusterId") != null) {
                                String clusterHex = String.valueOf(run.get("clusterId")).replace("-", "");
                                String domain = clusterHex.length() >= 8
                                        ? "c-" + clusterHex.substring(0, 8) + ".seang.shop"
                                        : "seang.shop";
                                String slug = appName.toLowerCase().replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
                                String wsPart = project.getWorkspaceId() != null ? "ws-seang-" + project.getUserUuid().toString().replace("-", "").substring(0, 6) : "";
                                String host = StringUtils.hasText(wsPart) ? (slug + "-" + wsPart) : slug;
                                effectiveUrl = "https://" + host + "." + domain;
                                deployUrl = effectiveUrl;
                            }
                            if (!"DEPLOYED".equalsIgnoreCase(project.getStatus()) || !StringUtils.hasText(project.getDeployUrl())) {
                                try {
                                    updateProjectStatusUseCase.updateProjectStatus(id, "DEPLOYED", effectiveUrl);
                                } catch (Exception ignored2) {
                                }
                            }
                        }

                        // The build does not report a failure itself, so the project follows its newest one
                        String followed = i == 0 && project != null
                                ? statusFromNewestBuild(project, mappedStatus, updated, buildNumObj != null || queueItemObj != null)
                                : null;
                        if (followed != null) {
                            try {
                                updateProjectStatusUseCase.updateProjectStatus(id, followed, null);
                            } catch (Exception ignored2) {
                            }
                        }

                        Map<String, Object> rel = new LinkedHashMap<>();
                        rel.put("id", runId != null ? String.valueOf(runId) : UUID.randomUUID().toString());
                        rel.put("projectId", id.toString());
                        rel.put("appName", appName);
                        rel.put("versionNumber", versionNum);
                        rel.put("versionName", rollbackTo != null ? "Back to build #" + rollbackTo
                                : buildNumObj != null ? "Build #" + buildNumObj : "v" + versionNum);
                        if (rollbackTo != null) rel.put("rollbackTo", rollbackTo);
                        rel.put("branch", runBranch);
                        if (framework != null) rel.put("framework", framework);
                        if (appPort != null) rel.put("appPort", appPort);
                        if (deployUrl != null) rel.put("url", deployUrl);
                        if (repoUrl != null) rel.put("repoUrl", repoUrl);
                        if (repoFullName != null) rel.put("repoFullName", repoFullName);
                        rel.put("triggerType", rollbackTo != null ? "ROLLBACK" : "MANUAL");
                        rel.put("status", mappedStatus);
                        if (buildNumObj != null) rel.put("buildNumber", buildNumObj);
                        if (queueItemObj != null) rel.put("queueItemId", String.valueOf(queueItemObj));
                        rel.put("jenkinsJobName", run.get("jenkinsJobName") != null ? String.valueOf(run.get("jenkinsJobName")) : "monolith-deploy-pipeline");
                        rel.put("createdAt", created);
                        rel.put("updatedAt", updated);
                        if ("DEPLOYED".equals(mappedStatus)) rel.put("deployedAt", updated);
                        releases.add(rel);
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall through cleanly if orchestrator is temporarily unavailable
        }

        return ResponseEntity.ok(releases);
    }

    /**
     * What the newest build says about a project that is not live; null when nothing changes.
     *
     * @param inJenkins whether Jenkins took the build, so that it will end some day
     */
    private static String statusFromNewestBuild(ProjectAggregate project, String buildStatus, String buildUpdatedAt, boolean inJenkins) {
        boolean failed = "FAILED".equals(buildStatus) || "CANCELED".equals(buildStatus);
        if (failed && "DEPLOYING".equalsIgnoreCase(project.getStatus())) {
            // Right after a redeploy the new build is not listed yet, and the newest one is still the old failure
            return endedBefore(buildUpdatedAt, project.getUpdatedAt()) ? null : "FAILED";
        }
        boolean active = "BUILDING".equals(buildStatus) || "PENDING".equals(buildStatus);
        return active && inJenkins && "FAILED".equalsIgnoreCase(project.getStatus()) ? "DEPLOYING" : null;
    }

    private static boolean endedBefore(String buildUpdatedAt, Instant deployingSince) {
        try {
            return deployingSince != null && Instant.parse(buildUpdatedAt).isBefore(deployingSince);
        } catch (java.time.format.DateTimeParseException ex) {
            return false;
        }
    }

    @PatchMapping("/{id}/status")
    public ResponseEntity<Map<String, Object>> updateProjectStatus(
            @PathVariable UUID id,
            @RequestBody Map<String, String> body,
            Authentication authentication
    ) {
        return getProjectUseCase.getProjectById(id)
                .map(project -> {
                    if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<Map<String, Object>>build();
                    }
                    String status = body != null && body.get("status") != null ? body.get("status").trim().toUpperCase() : "FAILED";
                    String deployUrl = body != null ? body.get("deployUrl") : null;
                    if ("FAILED".equals(status) && MonolithBuildStarter.isLive(project)) {
                        // Only its next version failed to build; the app itself still runs
                        return ResponseEntity.ok(Map.<String, Object>of(
                                "projectId", id.toString(),
                                "status", project.getStatus()
                        ));
                    }
                    updateProjectStatusUseCase.updateProjectStatus(id, status, deployUrl);
                    return ResponseEntity.ok(Map.<String, Object>of(
                            "projectId", id.toString(),
                            "status", status
                    ));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteProject(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        return getProjectUseCase.getProjectById(id)
                .map(project -> {
                    if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<Map<String, Object>>build();
                    }
                    String projectName = project.getName();
                    // Before the delete: once the record is gone, a cleanup that did not start cannot be retried.
                    ProjectCleanupService.CleanupResult cleanup;
                    try {
                        cleanup = projectCleanupService.start(project, authHeader);
                    } catch (ProjectCleanupService.CleanupNotStartedException ex) {
                        // Not 502: Cloudflare replaces that answer with its own page, and the message would be lost.
                        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.<String, Object>of("message", ex.getMessage()));
                    }
                    deleteProjectUseCase.deleteProject(id);
                    projectDeploySettingsService.delete(id);
                    archives.delete(id);
                    // The reports are found by name too, so they belong to the other project as well.
                    if (StringUtils.hasText(projectName) && !cleanup.appKept()) {
                        Thread.ofVirtual().start(() -> {
                            try {
                                String url = securityScannerServiceUrl.replaceAll("/+$", "")
                                        + "/api/v1/projects/" + id + "/security-report?fallbackProjectName="
                                        + java.net.URLEncoder.encode(projectName.trim(), java.nio.charset.StandardCharsets.UTF_8);
                                HttpHeaders headers = new HttpHeaders();
                                if (StringUtils.hasText(authHeader)) {
                                    headers.set(HttpHeaders.AUTHORIZATION, authHeader);
                                }
                                restTemplate.exchange(url, HttpMethod.DELETE, new HttpEntity<>(headers), Map.class);
                            } catch (Exception ignored) {
                            }
                        });
                    }
                    return ResponseEntity.ok(Map.<String, Object>of(
                            "projectId", id.toString(),
                            "deleted", true,
                            "cleanupStarted", cleanup.started(),
                            "appKept", cleanup.appKept()
                    ));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/sonarqube")
    public ResponseEntity<Map<String, Object>> getProjectCodeQuality(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        return getProjectUseCase.getProjectById(id)
                .map(project -> {
                    if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<Map<String, Object>>build();
                    }
                    Map<String, Object> resp = new java.util.LinkedHashMap<>();
                    resp.put("projectId", id.toString());
                    resp.put("projectKey", project.getName());
                    resp.put("available", false);
                    resp.put("qualityGateStatus", "PENDING");
                    resp.put("bugs", 0);
                    resp.put("vulnerabilities", 0);
                    resp.put("codeSmells", 0);
                    resp.put("coverage", null);
                    resp.put("duplicatedLinesDensity", null);
                    resp.put("conditions", List.of());
                    resp.put("message", "Enable Code Quality & Static Analysis during deployment to populate quality metrics.");
                    return ResponseEntity.ok(resp);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/defectdojo")
    public ResponseEntity<Map<String, Object>> getProjectSecurityFindings(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        return getProjectUseCase.getProjectById(id)
                .map(project -> {
                    if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<Map<String, Object>>build();
                    }
                    Map<String, Object> resp = new java.util.LinkedHashMap<>();
                    resp.put("projectId", id.toString());
                    resp.put("available", false);
                    resp.put("accessStatus", "PENDING");
                    resp.put("productName", project.getName());
                    resp.put("findingsCount", 0);
                    resp.put("message", "Container vulnerability findings will appear here after the first completed security scan.");
                    return ResponseEntity.ok(resp);
                })
                .orElse(ResponseEntity.notFound().build());
    }
}

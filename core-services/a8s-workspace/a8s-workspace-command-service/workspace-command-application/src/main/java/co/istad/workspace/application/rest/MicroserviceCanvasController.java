package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.service.ProjectCleanupService;
import co.istad.workspace.application.service.ProjectNames;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.CreateProjectUseCase;
import co.istad.workspace.service.port.input.DeleteProjectUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import co.istad.workspace.service.port.output.ProjectRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

@RestController
@RequestMapping("/api/v1/projects/microservices")
@RequiredArgsConstructor
@Slf4j
public class MicroserviceCanvasController {

    private final CreateProjectUseCase createProjectUseCase;
    private final DeleteProjectUseCase deleteProjectUseCase;
    private final ProjectCleanupService projectCleanupService;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final GetProjectUseCase getProjectUseCase;
    private final GetWorkspaceUseCase getWorkspaceUseCase;
    private final ProjectRepositoryPort projectRepositoryPort;
    private final PlanEntitlementGuard planEntitlementGuard;
    private final ObjectMapper objectMapper;

    @Value("${orchestrator.service-url:http://localhost:20266}")
    private String orchestratorServiceUrl;

    @Value("${cluster.service-url:http://localhost:20260}")
    private String clusterServiceUrl;

    @Value("${platform.default-domain:seang.shop}")
    private String defaultPlatformDomain;

    private final RestTemplate restTemplate = new RestTemplate();

    public record CanvasEnvEntry(String name, String value, Boolean secret) {}

    public record CanvasRelationshipEntry(String name, String value) {}

    public record CanvasServiceItem(
            String name,
            String repoProvider,
            String repoUrl,
            String repoFullName,
            String serviceModule,
            String path,
            String manifest,
            String branch,
            Integer appPort,
            String serviceType,
            String framework,
            Boolean exposePublic,
            Boolean primaryPublic,
            String repoCredentialsId,
            Double canvasPositionX,
            Double canvasPositionY,
            List<CanvasEnvEntry> env,
            List<CanvasRelationshipEntry> relationships,
            List<String> dependsOn
    ) {}

    public record DeployMicroservicesRequest(
            String userId,
            String workspaceId,
            String projectName,
            String branch,
            String targetClusterId,
            String platformDomain,
            Boolean enableCodeQualityScan,
            Boolean enableSecurityReport,
            Boolean enableSonarQubeScan,
            Boolean uploadDefectDojo,
            List<CanvasServiceItem> services
    ) {}

    @PostMapping
    public ResponseEntity<Map<String, Object>> createAndDeployMicroservices(
            @RequestBody DeployMicroservicesRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        if (request == null || !StringUtils.hasText(request.projectName())) {
            return ResponseEntity.badRequest().body(Map.of("message", "projectName is required."));
        }
        if (request.services() == null || request.services().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "At least one microservice is required."));
        }

        if (!TenantSecurityUtils.isAdmin(authentication)
                && !planEntitlementGuard.hasFeature(authentication, "MICROSERVICE_ROUTING")) {
            return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                    "message", "Microservice deployments require the Pro or Premium plan. Upgrade your workspace to continue.",
                    "requiredPlan", "PRO"
            ));
        }

        UUID ownerUserUuid = resolveUserUuid(request.userId(), authentication);
        if (ownerUserUuid == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Could not resolve authenticated user ID."));
        }

        WorkspaceAggregate workspace = resolveWorkspace(request.workspaceId(), ownerUserUuid);
        if (workspace == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "message", "Workspace not found. Complete onboarding first."
            ));
        }

        // Checked before anything is created, so a refused deployment leaves nothing behind.
        Optional<String> refusal = findDeploymentRefusal(workspace, request.targetClusterId(), authentication);
        if (refusal.isPresent()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", refusal.get()));
        }

        if (!ProjectNames.sharing(getProjectUseCase.getProjectsByWorkspaceId(workspace.getId()), request.projectName(), null).isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ProjectNames.TAKEN));
        }

        CanvasServiceItem primaryService = request.services().stream()
                .filter(s -> Boolean.TRUE.equals(s.primaryPublic()) || "gateway".equalsIgnoreCase(s.serviceType()))
                .findFirst()
                .orElse(request.services().getFirst());

        CreateProjectUseCase.CreateProjectCommand command = new CreateProjectUseCase.CreateProjectCommand(
                workspace.getId(),
                ownerUserUuid,
                request.projectName().trim(),
                "MICROSERVICES",
                primaryService.repoUrl(),
                primaryService.repoFullName(),
                StringUtils.hasText(primaryService.repoProvider()) ? primaryService.repoProvider().toUpperCase() : "GITHUB",
                StringUtils.hasText(request.branch()) ? request.branch().trim() : "main",
                StringUtils.hasText(primaryService.framework()) ? primaryService.framework().trim() : "microservices",
                primaryService.appPort() != null ? primaryService.appPort() : 8080,
                true
        );

        ProjectAggregate created = createProjectUseCase.createProject(command);
        persistServicesConfig(created, request.services());
        ResponseEntity<Map<String, Object>> orchestratorResponse =
                triggerOrchestratorDeploy(created, workspace, ownerUserUuid, request, authHeader, HttpStatus.CREATED);
        if (!orchestratorResponse.getStatusCode().is2xxSuccessful()) {
            try {
                deleteProjectUseCase.deleteProject(created.getId());
            } catch (Exception rollbackEx) {
                log.error("Saga rollback failed for project {}: {}", created.getId(), rollbackEx.getMessage());
            }
        }
        return orchestratorResponse;
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getMicroserviceProject(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> existingOpt = getProjectUseCase.getProjectById(id);
        if (existingOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Microservice project not found."));
        }
        ProjectAggregate project = existingOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }
        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).orElse(null);
        String workspaceNamespace = workspace != null ? workspace.getNamespace() : null;

        List<Map<String, Object>> parsedServices = readPersistedServices(project);
        Map<String, Object> readiness = buildLiveReadiness(project, workspaceNamespace, parsedServices, authHeader);
        List<Map<String, Object>> publicUrls = buildPublicUrls(project, parsedServices, readiness);
        boolean isLiveReady = Boolean.TRUE.equals(readiness.get("ready"));
        String effectiveStatus = project.getStatus() != null ? project.getStatus() : "INITIALIZING";
        if (isLiveReady && ("INITIALIZING".equalsIgnoreCase(effectiveStatus)
                || "DEPLOYING".equalsIgnoreCase(effectiveStatus)
                || "BUILDING".equalsIgnoreCase(effectiveStatus)
                || "PENDING".equalsIgnoreCase(effectiveStatus))) {
            effectiveStatus = "RUNNING";
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", project.getId().toString());
        body.put("name", project.getName());
        body.put("architectureType", project.getArchitectureType() != null ? project.getArchitectureType() : "MICROSERVICES");
        body.put("status", effectiveStatus);
        body.put("deployUrl", project.getDeployUrl());
        body.put("autoDeployEnabled", project.isAutoDeployEnabled());
        body.put("repoProvider", project.getRepoProvider() != null ? project.getRepoProvider() : "GITHUB");
        body.put("branch", project.getBranch() != null ? project.getBranch() : "master");
        body.put("workspaceId", project.getWorkspaceId() != null ? project.getWorkspaceId().toString() : null);
        body.put("workspaceNamespace", workspaceNamespace);
        body.put("createdAt", project.getCreatedAt() != null ? project.getCreatedAt().toString() : java.time.Instant.now().toString());
        body.put("updatedAt", project.getUpdatedAt() != null ? project.getUpdatedAt().toString() : (project.getCreatedAt() != null ? project.getCreatedAt().toString() : java.time.Instant.now().toString()));
        body.put("publicUrls", publicUrls);
        body.put("services", parsedServices);
        body.put("readiness", readiness);
        body.put("platformDomain", defaultPlatformDomain);
        body.put("rollbackAvailable", false);
        body.put("rollbackOptions", List.of());
        body.put("jenkinsJobName", "deploy-microservices");
        return ResponseEntity.ok(body);
    }

    @GetMapping("/{id}/runtime-pods")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> getMicroserviceRuntimePods(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> existingOpt = getProjectUseCase.getProjectById(id);
        if (existingOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Microservice project not found."));
        }
        ProjectAggregate project = existingOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }
        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).orElse(null);
        String workspaceNamespace = workspace != null ? workspace.getNamespace() : null;
        List<Map<String, Object>> parsedServices = readPersistedServices(project);

        List<Map<String, Object>> allPods = new ArrayList<>();
        if (StringUtils.hasText(workspaceNamespace)) {
            try {
                HttpHeaders headers = new HttpHeaders();
                if (StringUtils.hasText(authHeader)) {
                    headers.set(HttpHeaders.AUTHORIZATION, authHeader);
                }
                String url = clusterServiceUrl.replaceAll("/+$", "")
                        + "/api/v1/clusters/namespace-pods?namespace="
                        + java.net.URLEncoder.encode(workspaceNamespace.trim(), java.nio.charset.StandardCharsets.UTF_8);
                ResponseEntity<Map> resp = restTemplate.exchange(
                        url,
                        HttpMethod.GET,
                        new HttpEntity<>(headers),
                        Map.class
                );
                Map<String, Object> payload = resp.getBody();
                if (payload != null && payload.get("pods") instanceof List<?> podList) {
                    for (Object item : podList) {
                        if (item instanceof Map<?, ?> m) {
                            allPods.add((Map<String, Object>) m);
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("Could not query runtime pods for namespace {}: {}", workspaceNamespace, ex.getMessage());
            }
        }

        String projectSlug = slugify(project.getName());
        List<Map<String, Object>> servicePodGroups = new ArrayList<>();
        for (Map<String, Object> svc : parsedServices) {
            String serviceId = String.valueOf(svc.getOrDefault("id", "")).trim();
            String serviceName = String.valueOf(svc.getOrDefault("name", "")).trim();
            String svcSlug = slugify(serviceName);
            String runtimeName = projectSlug + "-" + svcSlug;
            if (runtimeName.length() > 63) {
                runtimeName = runtimeName.substring(0, 63).replaceAll("-+$", "");
            }

            List<String> prefixes = new ArrayList<>();
            if (StringUtils.hasText(runtimeName)) prefixes.add(runtimeName.toLowerCase(Locale.ROOT));
            if (StringUtils.hasText(svcSlug)) {
                prefixes.add(("workspace-stack-" + svcSlug).toLowerCase(Locale.ROOT));
                prefixes.add(svcSlug.toLowerCase(Locale.ROOT));
            }

            List<Map<String, Object>> matchedPods = new ArrayList<>();
            for (Map<String, Object> pod : allPods) {
                String podName = String.valueOf(pod.getOrDefault("name", "")).trim();
                String lowerPod = podName.toLowerCase(Locale.ROOT);
                boolean matched = prefixes.stream().anyMatch(p -> lowerPod.equals(p) || lowerPod.startsWith(p + "-"));
                if (matched) {
                    Map<String, Object> podOut = new LinkedHashMap<>();
                    podOut.put("name", podName);
                    podOut.put("phase", String.valueOf(pod.getOrDefault("status", "Unknown")));
                    podOut.put("podIP", pod.get("podIP") != null ? String.valueOf(pod.get("podIP")) : null);
                    podOut.put("nodeName", pod.get("nodeName") != null ? String.valueOf(pod.get("nodeName")) : null);
                    podOut.put("restarts", pod.getOrDefault("restarts", 0));
                    podOut.put("containers", pod.getOrDefault("containers", List.of()));
                    matchedPods.add(podOut);
                }
            }

            Map<String, Object> svcOut = new LinkedHashMap<>();
            svcOut.put("serviceId", serviceId);
            svcOut.put("serviceName", serviceName);
            svcOut.put("runtimeServiceName", runtimeName);
            svcOut.put("pods", matchedPods);
            servicePodGroups.add(svcOut);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("projectId", project.getId().toString());
        response.put("namespace", workspaceNamespace);
        response.put("services", servicePodGroups);
        return ResponseEntity.ok(response);
    }

    @GetMapping("/{id}/runtime-logs")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> getMicroserviceRuntimeLogs(
            @PathVariable UUID id,
            @RequestParam("podName") String podName,
            @RequestParam(value = "container", required = false) String container,
            @RequestParam(value = "tailLines", defaultValue = "200") int tailLines,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> existingOpt = getProjectUseCase.getProjectById(id);
        if (existingOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Microservice project not found."));
        }
        ProjectAggregate project = existingOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }
        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).orElse(null);
        String workspaceNamespace = workspace != null ? workspace.getNamespace() : null;
        if (!StringUtils.hasText(workspaceNamespace)) {
            return ResponseEntity.badRequest().body(Map.of("message", "Workspace namespace is not available yet."));
        }

        int safeTailLines = Math.max(10, Math.min(tailLines, 2000));
        try {
            HttpHeaders headers = new HttpHeaders();
            if (StringUtils.hasText(authHeader)) {
                headers.set(HttpHeaders.AUTHORIZATION, authHeader);
            }
            StringBuilder url = new StringBuilder(clusterServiceUrl.replaceAll("/+$", ""))
                    .append("/api/v1/clusters/pod-logs?namespace=")
                    .append(java.net.URLEncoder.encode(workspaceNamespace.trim(), java.nio.charset.StandardCharsets.UTF_8))
                    .append("&podName=")
                    .append(java.net.URLEncoder.encode(podName.trim(), java.nio.charset.StandardCharsets.UTF_8))
                    .append("&tailLines=").append(safeTailLines);
            if (StringUtils.hasText(container)) {
                url.append("&container=")
                        .append(java.net.URLEncoder.encode(container.trim(), java.nio.charset.StandardCharsets.UTF_8));
            }
            ResponseEntity<Map> resp = restTemplate.exchange(
                    url.toString(),
                    HttpMethod.GET,
                    new HttpEntity<>(headers),
                    Map.class
            );
            Map<String, Object> body = resp.getBody() != null ? new LinkedHashMap<>(resp.getBody()) : new LinkedHashMap<>();
            body.put("fetchedAt", java.time.Instant.now().toString());
            return ResponseEntity.ok(body);
        } catch (Exception ex) {
            log.warn("Could not fetch pod logs for {}/{}: {}", workspaceNamespace, podName, ex.getMessage());
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("connected", false);
            err.put("namespace", workspaceNamespace);
            err.put("podName", podName);
            err.put("logs", "");
            err.put("containers", List.of());
            err.put("error", "Could not fetch pod logs: " + ex.getMessage());
            err.put("fetchedAt", java.time.Instant.now().toString());
            return ResponseEntity.ok(err);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildLiveReadiness(
            ProjectAggregate project,
            String workspaceNamespace,
            List<Map<String, Object>> parsedServices,
            String authHeader
    ) {
        Map<String, Object> readiness = new LinkedHashMap<>();
        readiness.put("projectId", project.getId().toString());
        readiness.put("namespace", workspaceNamespace);
        readiness.put("projectStatus", project.getStatus() != null ? project.getStatus() : "INITIALIZING");

        int expected = parsedServices != null ? parsedServices.size() : 0;
        boolean reachable = false;
        Map<String, Map<String, Object>> deploymentsByName = new HashMap<>();
        Set<String> serviceNames = new HashSet<>();
        Map<String, String> ingressHostByName = new HashMap<>();
        String resolvedClusterDomain = null;

        if (StringUtils.hasText(workspaceNamespace)) {
            try {
                HttpHeaders headers = new HttpHeaders();
                if (StringUtils.hasText(authHeader)) {
                    headers.set(HttpHeaders.AUTHORIZATION, authHeader);
                }
                String url = clusterServiceUrl.replaceAll("/+$", "")
                        + "/api/v1/clusters/namespace-readiness?namespace="
                        + java.net.URLEncoder.encode(workspaceNamespace.trim(), java.nio.charset.StandardCharsets.UTF_8);
                ResponseEntity<Map> resp = restTemplate.exchange(
                        url,
                        HttpMethod.GET,
                        new HttpEntity<>(headers),
                        Map.class
                );
                Map<String, Object> payload = resp.getBody();
                if (payload != null) {
                    reachable = Boolean.TRUE.equals(payload.get("reachable"));
                    if (payload.get("clusterDomain") instanceof String cd && StringUtils.hasText(cd)) {
                        resolvedClusterDomain = cd.trim();
                    }
                    if (payload.get("deployments") instanceof List<?> depList) {
                        for (Object item : depList) {
                            if (item instanceof Map<?, ?> m && m.get("name") instanceof String depName) {
                                deploymentsByName.put(depName.toLowerCase(Locale.ROOT), (Map<String, Object>) m);
                            }
                        }
                    }
                    if (payload.get("services") instanceof List<?> svcList) {
                        for (Object item : svcList) {
                            if (item instanceof Map<?, ?> m && m.get("name") instanceof String svcName) {
                                serviceNames.add(svcName.toLowerCase(Locale.ROOT));
                            }
                        }
                    }
                    if (payload.get("ingresses") instanceof List<?> ingList) {
                        for (Object item : ingList) {
                            if (item instanceof Map<?, ?> m && m.get("name") instanceof String ingName
                                    && m.get("hosts") instanceof String hosts && StringUtils.hasText(hosts) && !"*".equals(hosts.trim())) {
                                String firstHost = hosts.split(",")[0].trim();
                                if (StringUtils.hasText(firstHost)) {
                                    ingressHostByName.put(ingName.toLowerCase(Locale.ROOT), firstHost);
                                }
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("Could not query live namespace readiness for {}: {}", workspaceNamespace, ex.getMessage());
            }
        }
        if (resolvedClusterDomain != null) {
            readiness.put("clusterDomain", resolvedClusterDomain);
        }
        if (!ingressHostByName.isEmpty()) {
            readiness.put("ingressHosts", ingressHostByName);
        }

        String projectSlug = slugify(project.getName());
        List<Map<String, Object>> serviceStatuses = new ArrayList<>();
        int presentCount = 0;
        int readyCount = 0;

        if (parsedServices != null) {
            for (Map<String, Object> svc : parsedServices) {
                String svcName = String.valueOf(svc.getOrDefault("name", "")).trim();
                String svcSlug = slugify(svcName);
                String runtimeName = (projectSlug + "-" + svcSlug);
                if (runtimeName.length() > 63) {
                    runtimeName = runtimeName.substring(0, 63).replaceAll("-+$", "");
                }

                Map<String, Object> dep = deploymentsByName.get(runtimeName.toLowerCase(Locale.ROOT));
                if (dep == null) {
                    dep = deploymentsByName.get(svcSlug.toLowerCase(Locale.ROOT));
                }
                boolean deploymentPresent = dep != null;
                boolean servicePresent = serviceNames.contains(runtimeName.toLowerCase(Locale.ROOT))
                        || serviceNames.contains(svcSlug.toLowerCase(Locale.ROOT));

                int desiredReplicas = 0;
                int availableReplicas = 0;
                boolean deploymentReady = false;
                if (dep != null) {
                    String readyStr = String.valueOf(dep.getOrDefault("ready", "0/0"));
                    String[] parts = readyStr.split("/");
                    if (parts.length == 2) {
                        try {
                            availableReplicas = Integer.parseInt(parts[0].trim());
                            desiredReplicas = Integer.parseInt(parts[1].trim());
                        } catch (NumberFormatException ignored) {}
                    }
                    String depStatus = String.valueOf(dep.getOrDefault("status", ""));
                    // One working copy serves visitors. Waiting for the others would show a live project as
                    // pending each time it is given more copies.
                    deploymentReady = availableReplicas > 0
                            || "Ready".equalsIgnoreCase(depStatus);
                }

                if (deploymentPresent || servicePresent) presentCount++;
                boolean svcReady = deploymentPresent && deploymentReady;
                if (svcReady) readyCount++;

                Map<String, Object> svcRec = new LinkedHashMap<>();
                svcRec.put("name", svcName);
                svcRec.put("runtimeServiceName", runtimeName);
                svcRec.put("serviceType", svc.get("serviceType"));
                svcRec.put("appPort", svc.get("appPort"));
                svcRec.put("deploymentPresent", deploymentPresent);
                svcRec.put("deploymentReady", deploymentReady);
                svcRec.put("desiredReplicas", desiredReplicas);
                svcRec.put("availableReplicas", availableReplicas);
                svcRec.put("servicePresent", servicePresent);
                svcRec.put("ready", svcReady);
                serviceStatuses.add(svcRec);
            }
        }

        boolean allReady = expected > 0 && readyCount >= expected;
        readiness.put("ready", allReady);
        readiness.put("kubernetesReachable", reachable);
        readiness.put("expectedServices", expected);
        readiness.put("presentServices", presentCount);
        readiness.put("readyServices", readyCount);
        readiness.put("services", serviceStatuses);
        if (allReady) {
            readiness.put("message", "All " + expected + " workspace services are ready.");
        } else if (!reachable) {
            readiness.put("message", "Waiting for cluster agent connection to verify workspace services...");
        } else {
            readiness.put("message", readyCount + "/" + expected + " workspace services ready. Waiting for remaining services...");
        }
        return readiness;
    }

    private static String slugify(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return raw.trim()
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
    }

    @PutMapping("/{id}/canvas")
    public ResponseEntity<Map<String, Object>> updateAndRedeployMicroservices(
            @PathVariable UUID id,
            @RequestBody DeployMicroservicesRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        if (request == null || request.services() == null || request.services().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "At least one microservice is required."));
        }

        Optional<ProjectAggregate> existingOpt = getProjectUseCase.getProjectById(id);
        if (existingOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Microservice project not found."));
        }

        ProjectAggregate project = existingOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }

        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId())
                .orElseGet(() -> resolveWorkspace(request.workspaceId(), project.getUserUuid()));
        if (workspace == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "Workspace not found."));
        }

        Optional<String> refusal = findDeploymentRefusal(workspace, request.targetClusterId(), authentication);
        if (refusal.isPresent()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", refusal.get()));
        }

        persistServicesConfig(project, request.services());
        return triggerOrchestratorDeploy(project, workspace, project.getUserUuid(), request, authHeader, HttpStatus.OK);
    }

    @PostMapping("/{id}/redeploy")
    public ResponseEntity<Map<String, Object>> redeployMicroservices(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> existingOpt = getProjectUseCase.getProjectById(id);
        if (existingOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Microservice project not found."));
        }

        ProjectAggregate project = existingOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }

        List<CanvasServiceItem> services = readPersistedServiceItems(project);

        if (services.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "message", "No saved services configuration found for this workspace yet. Deploy once from the Microservice Canvas so Redeploy Workspace can reuse your services."
            ));
        }

        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId())
                .orElseGet(() -> resolveWorkspace(null, project.getUserUuid()));
        if (workspace == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "Workspace not found."));
        }

        String branch = StringUtils.hasText(project.getBranch()) ? project.getBranch().trim() : "master";

        DeployMicroservicesRequest redeployRequest = new DeployMicroservicesRequest(
                project.getUserUuid() != null ? project.getUserUuid().toString() : null,
                workspace.getId().toString(),
                project.getName(),
                branch,
                null,
                null,
                false,
                true,
                false,
                true,
                services
        );

        Optional<String> refusal = findDeploymentRefusal(workspace, redeployRequest.targetClusterId(), authentication);
        if (refusal.isPresent()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", refusal.get()));
        }
        return triggerOrchestratorDeploy(project, workspace, project.getUserUuid(), redeployRequest, authHeader, HttpStatus.OK);
    }

    ResponseEntity<Map<String, Object>> triggerWebhookRedeploy(UUID projectId, String branchOverride, String internalWebhookKey) {
        Optional<ProjectAggregate> existingOpt = getProjectUseCase.getProjectById(projectId);
        if (existingOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Microservice project not found."));
        }
        ProjectAggregate project = existingOpt.get();
        List<CanvasServiceItem> services = readPersistedServiceItems(project);
        if (services.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "No saved services configuration found for webhook redeploy."));
        }
        WorkspaceAggregate workspace = getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId())
                .orElseGet(() -> resolveWorkspace(null, project.getUserUuid()));
        if (workspace == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "Workspace not found."));
        }
        String branch = StringUtils.hasText(branchOverride)
                ? branchOverride.trim()
                : (StringUtils.hasText(project.getBranch()) ? project.getBranch().trim() : "master");

        String servicesJson;
        try {
            servicesJson = buildJenkinsServicesJson(services, branch, true);
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", "Failed to serialize services payload: " + ex.getMessage()));
        }

        Map<String, Object> orchestratorBody = new LinkedHashMap<>();
        orchestratorBody.put("projectId", project.getId());
        orchestratorBody.put("clusterId", null);
        orchestratorBody.put("userId", project.getUserUuid() != null ? project.getUserUuid().toString() : "");
        orchestratorBody.put("workspaceId", StringUtils.hasText(workspace.getNamespace())
                ? workspace.getNamespace()
                : workspace.getId().toString());
        orchestratorBody.put("projectName", project.getName());
        orchestratorBody.put("platformDomain", defaultPlatformDomain);
        orchestratorBody.put("gitopsBranch", "master");
        orchestratorBody.put("targetCluster", "");
        orchestratorBody.put("servicesJson", servicesJson);
        orchestratorBody.put("enableSonarQubeScan", false);
        orchestratorBody.put("uploadDefectDojo", true);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-A8S-Internal-Key", internalWebhookKey);

        String url = orchestratorServiceUrl.replaceAll("/+$", "") + "/api/v1/pipelines/microservices/webhook-deploy";
        try {
            @SuppressWarnings("unchecked")
            ResponseEntity<Map> resp = restTemplate.postForEntity(url, new HttpEntity<>(orchestratorBody, headers), Map.class);
            Map<String, Object> body = resp.getBody() != null ? new LinkedHashMap<>(resp.getBody()) : new LinkedHashMap<>();
            body.putIfAbsent("status", "TRIGGERED");
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
        } catch (Exception ex) {
            log.error("Webhook redeploy failed to reach orchestrator for project {}: {}", projectId, ex.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("message", "Failed to trigger pipeline orchestrator: " + ex.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteMicroserviceProject(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> existingOpt = getProjectUseCase.getProjectById(id);
        if (existingOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Microservice project not found."));
        }

        ProjectAggregate project = existingOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }

        // Before the delete: once the record is gone, a cleanup that did not start cannot be retried.
        try {
            projectCleanupService.start(project, authHeader);
        } catch (ProjectCleanupService.CleanupNotStartedException ex) {
            // Not 502: Cloudflare replaces that answer with its own page, and the message would be lost.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", ex.getMessage()));
        }
        deleteProjectUseCase.deleteProject(id);

        return ResponseEntity.noContent().build();
    }

    private Optional<String> findDeploymentRefusal(WorkspaceAggregate workspace, String targetCluster, Authentication authentication) {
        String workspaceName = StringUtils.hasText(workspace.getNamespace())
                ? workspace.getNamespace()
                : workspace.getId().toString();
        return workspaceOwnershipGuard.findDeploymentRefusal(workspaceName, targetCluster, authentication);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map<String, Object>> triggerOrchestratorDeploy(
            ProjectAggregate project,
            WorkspaceAggregate workspace,
            UUID ownerUserUuid,
            DeployMicroservicesRequest request,
            String authHeader,
            HttpStatus successStatus
    ) {
        String servicesJson;
        try {
            servicesJson = buildJenkinsServicesJson(request.services(), request.branch());
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", "Failed to serialize services payload: " + ex.getMessage()));
        }

        UUID parsedClusterId = tryParseUuid(request.targetClusterId());
        String targetCluster = parsedClusterId != null
                ? "cluster-" + parsedClusterId
                : (StringUtils.hasText(request.targetClusterId()) ? request.targetClusterId().trim() : "");

        Map<String, Object> orchestratorBody = new LinkedHashMap<>();
        orchestratorBody.put("projectId", project.getId());
        orchestratorBody.put("clusterId", parsedClusterId);
        orchestratorBody.put("userId", ownerUserUuid.toString());
        orchestratorBody.put("workspaceId", StringUtils.hasText(workspace.getNamespace())
                ? workspace.getNamespace()
                : workspace.getId().toString());
        orchestratorBody.put("projectName", StringUtils.hasText(request.projectName())
                ? request.projectName().trim()
                : project.getName());
        String resolvedPlatformDomain = resolvePlatformDomain(request.platformDomain(), parsedClusterId, authHeader);
        orchestratorBody.put("platformDomain", resolvedPlatformDomain);
        orchestratorBody.put("gitopsBranch", "master");
        orchestratorBody.put("targetCluster", targetCluster);
        orchestratorBody.put("servicesJson", servicesJson);
        boolean enableSonar = Boolean.TRUE.equals(request.enableCodeQualityScan())
                || Boolean.TRUE.equals(request.enableSonarQubeScan());
        boolean enableSecurity = request.enableSecurityReport() != null
                ? request.enableSecurityReport()
                : (request.uploadDefectDojo() != null ? request.uploadDefectDojo() : true);
        orchestratorBody.put("enableSonarQubeScan", enableSonar);
        orchestratorBody.put("uploadDefectDojo", enableSecurity);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (StringUtils.hasText(authHeader)) {
            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
        }

        String url = orchestratorServiceUrl.replaceAll("/+$", "") + "/api/v1/pipelines/microservices/deploy";
        Map<String, Object> response = new LinkedHashMap<>();
        String nowIso = java.time.Instant.now().toString();
        response.put("id", project.getId().toString());
        response.put("name", project.getName());
        response.put("architectureType", project.getArchitectureType() != null ? project.getArchitectureType() : "MICROSERVICES");
        response.put("branch", project.getBranch() != null ? project.getBranch() : "master");
        response.put("createdAt", project.getCreatedAt() != null ? project.getCreatedAt().toString() : nowIso);
        response.put("updatedAt", project.getUpdatedAt() != null ? project.getUpdatedAt().toString() : nowIso);
        response.put("projectId", project.getId().toString());
        response.put("projectName", project.getName());
        response.put("workspaceId", workspace.getId().toString());
        response.put("workspaceNamespace", workspace.getNamespace());
        response.put("targetCluster", targetCluster);
        response.put("jenkinsJobName", "deploy-microservices");

        try {
            ResponseEntity<Map> orchResp = restTemplate.exchange(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(orchestratorBody, headers),
                    Map.class
            );
            Map<String, Object> orchBody = orchResp.getBody();
            if (orchBody != null) {
                response.put("pipelineId", orchBody.get("pipelineId"));
                response.put("jenkinsJobName", orchBody.getOrDefault("jenkinsJobName", "deploy-microservices"));
                response.put("queueUrl", orchBody.get("queueUrl"));
                response.put("queueItemId", orchBody.get("queueItemId"));
                response.put("triggered", orchBody.getOrDefault("triggered", true));
                response.put("status", orchBody.getOrDefault("status", "QUEUED"));
                response.put("message", orchBody.get("message"));
            }
            return ResponseEntity.status(successStatus).body(response);
        } catch (Exception ex) {
            log.error("Failed to call orchestrator-service at {}: {}", url, ex.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "id", project.getId().toString(),
                    "projectId", project.getId().toString(),
                    "message", "Your project was saved, but its deployment could not be started. "
                            + "The build server may be unavailable. Please try again in a few minutes."
            ));
        }
    }

    private String buildJenkinsServicesJson(List<CanvasServiceItem> services, String defaultBranch) throws Exception {
        return buildJenkinsServicesJson(services, defaultBranch, false);
    }

    private String buildJenkinsServicesJson(List<CanvasServiceItem> services, String defaultBranch, boolean forceBranch) throws Exception {
        List<Map<String, Object>> jenkinsServices = new ArrayList<>();
        for (CanvasServiceItem svc : services) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", svc.name() != null ? svc.name().trim() : "service");
            item.put("serviceType", StringUtils.hasText(svc.serviceType()) ? svc.serviceType().trim() : "internal");
            item.put("repoUrl", svc.repoUrl() != null ? svc.repoUrl().trim() : "");
            String resolvedBranch = (forceBranch && StringUtils.hasText(defaultBranch))
                    ? defaultBranch.trim()
                    : (StringUtils.hasText(svc.branch())
                        ? svc.branch().trim()
                        : (StringUtils.hasText(defaultBranch) ? defaultBranch.trim() : "main"));
            item.put("branch", resolvedBranch);
            item.put("repoCredentialsId", svc.repoCredentialsId() != null ? svc.repoCredentialsId().trim() : "");
            item.put("framework", svc.framework() != null ? svc.framework().trim() : "");
            int resolvedPort = svc.appPort() != null && svc.appPort() > 0 ? svc.appPort() : 8080;
            item.put("appPort", String.valueOf(resolvedPort));
            item.put("imageTag", "");
            item.put("servicePath", StringUtils.hasText(svc.path()) ? svc.path().trim() : ".");
            item.put("serviceModule", svc.serviceModule() != null ? svc.serviceModule().trim() : "");
            item.put("exposePublic", Boolean.TRUE.equals(svc.exposePublic()));
            item.put("primaryPublic", Boolean.TRUE.equals(svc.primaryPublic()));

            List<CanvasEnvEntry> effectiveEnv = svc.env() != null ? new ArrayList<>(svc.env()) : new ArrayList<>();
            boolean hasServerPort = effectiveEnv.stream()
                    .anyMatch(e -> e != null && "SERVER_PORT".equalsIgnoreCase(e.name() != null ? e.name().trim() : ""));
            if (!hasServerPort) {
                effectiveEnv.add(new CanvasEnvEntry("SERVER_PORT", String.valueOf(resolvedPort), false));
            }
            item.put("envJson", !effectiveEnv.isEmpty()
                    ? objectMapper.writeValueAsString(effectiveEnv)
                    : "[]");
            item.put("relationships", svc.relationships() != null ? svc.relationships() : List.of());
            item.put("dependsOn", svc.dependsOn() != null ? svc.dependsOn() : List.of());
            jenkinsServices.add(item);
        }
        return objectMapper.writeValueAsString(jenkinsServices);
    }

    private UUID resolveUserUuid(String rawUserId, Authentication authentication) {
        UUID callerId = TenantSecurityUtils.resolveCallerUserId(authentication);
        if (callerId != null && !TenantSecurityUtils.isAdmin(authentication)) {
            return callerId;
        }
        UUID parsed = tryParseUuid(rawUserId);
        return parsed != null ? parsed : callerId;
    }

    private WorkspaceAggregate resolveWorkspace(String rawWorkspaceId, UUID ownerUserUuid) {
        UUID parsedWsId = tryParseUuid(rawWorkspaceId);
        if (parsedWsId != null) {
            Optional<WorkspaceAggregate> found = getWorkspaceUseCase.getWorkspaceById(parsedWsId);
            if (found.isPresent()) {
                return found.get();
            }
        }
        List<WorkspaceAggregate> userWorkspaces = getWorkspaceUseCase.getWorkspacesByUserUuid(ownerUserUuid);
        return userWorkspaces.isEmpty() ? null : userWorkspaces.getFirst();
    }

    private static UUID tryParseUuid(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private String resolvePlatformDomain(String requestedDomain, UUID clusterId, String authHeader) {
        if (StringUtils.hasText(requestedDomain)) {
            return requestedDomain.trim();
        }
        if (clusterId != null) {
            try {
                HttpHeaders headers = new HttpHeaders();
                if (StringUtils.hasText(authHeader)) {
                    headers.set(HttpHeaders.AUTHORIZATION, authHeader);
                }
                String url = clusterServiceUrl.replaceAll("/+$", "") + "/api/v1/clusters/" + clusterId;
                ResponseEntity<Map> resp = restTemplate.exchange(
                        url,
                        HttpMethod.GET,
                        new HttpEntity<>(headers),
                        Map.class
                );
                Map<String, Object> body = resp.getBody();
                if (body != null && body.get("defaultIngressDomain") instanceof String dom && StringUtils.hasText(dom)) {
                    return dom.trim();
                }
            } catch (Exception ex) {
                log.debug("Could not resolve cluster defaultIngressDomain for {}: {}", clusterId, ex.getMessage());
            }
        }
        return defaultPlatformDomain;
    }

    private void persistServicesConfig(ProjectAggregate project, List<CanvasServiceItem> services) {
        if (project == null || project.getId() == null || services == null) {
            return;
        }
        try {
            List<Map<String, Object>> normalized = new ArrayList<>();
            int idx = 0;
            for (CanvasServiceItem svc : services) {
                idx++;
                Map<String, Object> item = new LinkedHashMap<>();
                String svcName = StringUtils.hasText(svc.name()) ? svc.name().trim() : "service-" + idx;
                item.put("id", UUID.nameUUIDFromBytes((project.getId() + ":" + svcName).getBytes()).toString());
                item.put("name", svcName);
                item.put("serviceType", StringUtils.hasText(svc.serviceType()) ? svc.serviceType().trim() : "internal");
                item.put("repoProvider", StringUtils.hasText(svc.repoProvider()) ? svc.repoProvider().trim() : "github");
                item.put("repoUrl", svc.repoUrl() != null ? svc.repoUrl().trim() : "");
                item.put("repoFullName", svc.repoFullName() != null ? svc.repoFullName().trim() : "");
                item.put("serviceModule", svc.serviceModule() != null ? svc.serviceModule().trim() : "");
                item.put("path", StringUtils.hasText(svc.path()) ? svc.path().trim() : ".");
                item.put("manifest", svc.manifest() != null ? svc.manifest().trim() : "");
                item.put("branch", StringUtils.hasText(svc.branch()) ? svc.branch().trim() : "master");
                item.put("appPort", svc.appPort() != null && svc.appPort() > 0 ? svc.appPort() : 8080);
                item.put("framework", svc.framework() != null ? svc.framework().trim() : "");
                item.put("exposePublic", Boolean.TRUE.equals(svc.exposePublic()));
                item.put("primaryPublic", Boolean.TRUE.equals(svc.primaryPublic()));
                item.put("canvasPositionX", svc.canvasPositionX());
                item.put("canvasPositionY", svc.canvasPositionY());
                item.put("env", svc.env() != null ? svc.env() : List.of());
                item.put("relationships", svc.relationships() != null ? svc.relationships() : List.of());
                item.put("dependsOn", svc.dependsOn() != null ? svc.dependsOn() : List.of());
                normalized.add(item);
            }
            String json = objectMapper.writeValueAsString(normalized);
            java.time.Instant now = java.time.Instant.now();
            project.setServicesConfigJson(json);
            if (project.getCreatedAt() == null) {
                project.setCreatedAt(now);
            }
            project.setUpdatedAt(now);
            Optional<ProjectAggregate> existingOpt = projectRepositoryPort.findById(project.getId());
            if (existingOpt.isPresent()) {
                ProjectAggregate existing = existingOpt.get();
                existing.setServicesConfigJson(json);
                existing.setUpdatedAt(now);
                projectRepositoryPort.save(existing);
            } else {
                // Axon projection may not have committed the row yet — persist directly so services & publicUrl are never lost
                try {
                    projectRepositoryPort.save(project);
                } catch (Exception raceEx) {
                    // If Axon projection inserted the row concurrently, reload and update it
                    projectRepositoryPort.findById(project.getId()).ifPresent(existing -> {
                        existing.setServicesConfigJson(json);
                        existing.setUpdatedAt(now);
                        projectRepositoryPort.save(existing);
                    });
                }
            }
        } catch (Exception ex) {
            log.warn("Could not persist microservice services config for project {}: {}", project.getId(), ex.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readPersistedServices(ProjectAggregate project) {
        if (project == null || !StringUtils.hasText(project.getServicesConfigJson())) {
            return List.of();
        }
        try {
            return objectMapper.readValue(project.getServicesConfigJson(), List.class);
        } catch (Exception ex) {
            log.warn("Could not parse persisted services config for project {}: {}", project.getId(), ex.getMessage());
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    private List<CanvasServiceItem> readPersistedServiceItems(ProjectAggregate project) {
        List<Map<String, Object>> rawList = readPersistedServices(project);
        if (rawList.isEmpty()) {
            return List.of();
        }
        List<CanvasServiceItem> items = new ArrayList<>();
        for (Map<String, Object> raw : rawList) {
            List<CanvasEnvEntry> envEntries = new ArrayList<>();
            if (raw.get("env") instanceof List<?> rawEnv) {
                for (Object entry : rawEnv) {
                    if (entry instanceof Map<?, ?> m) {
                        Object n = m.get("name");
                        Object v = m.get("value");
                        Object s = m.get("secret");
                        envEntries.add(new CanvasEnvEntry(
                                n != null ? String.valueOf(n) : "",
                                v != null ? String.valueOf(v) : "",
                                Boolean.TRUE.equals(s)
                        ));
                    }
                }
            }
            List<CanvasRelationshipEntry> relEntries = new ArrayList<>();
            if (raw.get("relationships") instanceof List<?> rawRels) {
                for (Object entry : rawRels) {
                    if (entry instanceof Map<?, ?> m) {
                        Object n = m.get("name");
                        Object v = m.get("value");
                        relEntries.add(new CanvasRelationshipEntry(
                                n != null ? String.valueOf(n) : "",
                                v != null ? String.valueOf(v) : ""
                        ));
                    }
                }
            }
            List<String> dependsOn = new ArrayList<>();
            if (raw.get("dependsOn") instanceof List<?> rawDeps) {
                for (Object dep : rawDeps) {
                    if (dep != null) {
                        dependsOn.add(String.valueOf(dep));
                    }
                }
            }
            Integer appPort = raw.get("appPort") instanceof Number num ? num.intValue() : 8080;
            Double posX = raw.get("canvasPositionX") instanceof Number num ? num.doubleValue() : null;
            Double posY = raw.get("canvasPositionY") instanceof Number num ? num.doubleValue() : null;

            items.add(new CanvasServiceItem(
                    asString(raw.get("name")),
                    asString(raw.get("repoProvider")),
                    asString(raw.get("repoUrl")),
                    asString(raw.get("repoFullName")),
                    asString(raw.get("serviceModule")),
                    asString(raw.get("path")),
                    asString(raw.get("manifest")),
                    asString(raw.get("branch")),
                    appPort,
                    asString(raw.get("serviceType")),
                    asString(raw.get("framework")),
                    Boolean.TRUE.equals(raw.get("exposePublic")),
                    Boolean.TRUE.equals(raw.get("primaryPublic")),
                    asString(raw.get("repoCredentialsId")),
                    posX,
                    posY,
                    envEntries,
                    relEntries,
                    dependsOn
            ));
        }
        return items;
    }

    private static String asString(Object value) {
        return value != null ? String.valueOf(value) : null;
    }

    private List<Map<String, Object>> buildPublicUrls(ProjectAggregate project, List<Map<String, Object>> services) {
        return buildPublicUrls(project, services, null);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> buildPublicUrls(
            ProjectAggregate project,
            List<Map<String, Object>> services,
            Map<String, Object> readiness
    ) {
        List<Map<String, Object>> urls = new ArrayList<>();
        String projSlug = slugify(project.getName() != null ? project.getName() : "stack");
        String domain = defaultPlatformDomain;
        Map<String, String> liveIngressHosts = Map.of();
        if (readiness != null) {
            if (readiness.get("clusterDomain") instanceof String cd && StringUtils.hasText(cd)) {
                domain = cd.trim();
            }
            if (readiness.get("ingressHosts") instanceof Map<?, ?> m) {
                liveIngressHosts = (Map<String, String>) m;
            }
        }
        for (Map<String, Object> svc : services) {
            if (Boolean.TRUE.equals(svc.get("exposePublic"))) {
                String svcName = String.valueOf(svc.getOrDefault("name", "gateway"));
                String svcSlug = slugify(svcName);
                String runtimeName = (projSlug + "-" + svcSlug).toLowerCase(Locale.ROOT);
                String host = liveIngressHosts.get(runtimeName);
                if (!StringUtils.hasText(host)) {
                    host = liveIngressHosts.get(svcSlug);
                }
                if (!StringUtils.hasText(host)) {
                    host = svcSlug + "-" + projSlug + "." + domain;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("serviceId", svc.get("id"));
                entry.put("serviceName", svcName);
                entry.put("url", "https://" + host);
                entry.put("host", host);
                entry.put("primary", Boolean.TRUE.equals(svc.get("primaryPublic")));
                urls.add(entry);
            }
        }
        return urls;
    }
}

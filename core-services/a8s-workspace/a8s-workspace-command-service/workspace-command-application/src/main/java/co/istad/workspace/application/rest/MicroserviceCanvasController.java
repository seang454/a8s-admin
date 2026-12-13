package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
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

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", project.getId().toString());
        body.put("name", project.getName());
        body.put("architectureType", project.getArchitectureType() != null ? project.getArchitectureType() : "MICROSERVICES");
        body.put("status", project.getStatus() != null ? project.getStatus() : "INITIALIZING");
        body.put("deployUrl", project.getDeployUrl());
        body.put("autoDeployEnabled", project.isAutoDeployEnabled());
        body.put("repoProvider", project.getRepoProvider() != null ? project.getRepoProvider() : "GITHUB");
        body.put("branch", project.getBranch() != null ? project.getBranch() : "master");
        body.put("workspaceId", project.getWorkspaceId() != null ? project.getWorkspaceId().toString() : null);
        body.put("workspaceNamespace", workspace != null ? workspace.getNamespace() : null);
        body.put("createdAt", project.getCreatedAt() != null ? project.getCreatedAt().toString() : java.time.Instant.now().toString());
        body.put("updatedAt", project.getUpdatedAt() != null ? project.getUpdatedAt().toString() : (project.getCreatedAt() != null ? project.getCreatedAt().toString() : java.time.Instant.now().toString()));
        List<Map<String, Object>> parsedServices = readPersistedServices(project);
        List<Map<String, Object>> publicUrls = buildPublicUrls(project, parsedServices);
        body.put("publicUrls", publicUrls);
        body.put("services", parsedServices);
        body.put("platformDomain", defaultPlatformDomain);
        body.put("rollbackAvailable", false);
        body.put("rollbackOptions", List.of());
        body.put("jenkinsJobName", "deploy-microservices");
        return ResponseEntity.ok(body);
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

        return triggerOrchestratorDeploy(project, workspace, project.getUserUuid(), redeployRequest, authHeader, HttpStatus.OK);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteMicroserviceProject(
            @PathVariable UUID id,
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

        deleteProjectUseCase.deleteProject(id);
        return ResponseEntity.noContent().build();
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
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                    "id", project.getId().toString(),
                    "projectId", project.getId().toString(),
                    "message", "Project saved, but triggering Jenkins via orchestrator-service failed: " + ex.getMessage()
            ));
        }
    }

    private String buildJenkinsServicesJson(List<CanvasServiceItem> services, String defaultBranch) throws Exception {
        List<Map<String, Object>> jenkinsServices = new ArrayList<>();
        for (CanvasServiceItem svc : services) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", svc.name() != null ? svc.name().trim() : "service");
            item.put("serviceType", StringUtils.hasText(svc.serviceType()) ? svc.serviceType().trim() : "internal");
            item.put("repoUrl", svc.repoUrl() != null ? svc.repoUrl().trim() : "");
            item.put("branch", StringUtils.hasText(svc.branch())
                    ? svc.branch().trim()
                    : (StringUtils.hasText(defaultBranch) ? defaultBranch.trim() : "main"));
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
            project.setServicesConfigJson(json);
            projectRepositoryPort.findById(project.getId()).ifPresent(existing -> {
                existing.setServicesConfigJson(json);
                projectRepositoryPort.save(existing);
            });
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
        List<Map<String, Object>> urls = new ArrayList<>();
        String projSlug = project.getName() != null ? project.getName().trim().toLowerCase() : "stack";
        for (Map<String, Object> svc : services) {
            if (Boolean.TRUE.equals(svc.get("exposePublic"))) {
                String svcName = String.valueOf(svc.getOrDefault("name", "gateway"));
                String host = svcName + "-" + projSlug + "." + defaultPlatformDomain;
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

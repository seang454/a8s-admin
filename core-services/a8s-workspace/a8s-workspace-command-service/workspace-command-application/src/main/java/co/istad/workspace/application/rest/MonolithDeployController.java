package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.service.ProjectNames;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.domain.enums.SubscriptionTier;
import co.istad.workspace.service.port.input.CreateProjectUseCase;
import co.istad.workspace.service.port.input.CreateWorkspaceUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import co.istad.workspace.service.port.input.UpdateProjectStatusUseCase;
import co.istad.workspace.service.port.output.ProjectRepositoryPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;

import java.util.*;

@RestController
@RequestMapping("/api/v1/projects/monolithic")
@RequiredArgsConstructor
@Slf4j
public class MonolithDeployController {

    private final CreateProjectUseCase createProjectUseCase;
    private final GetProjectUseCase getProjectUseCase;
    private final GetWorkspaceUseCase getWorkspaceUseCase;
    private final CreateWorkspaceUseCase createWorkspaceUseCase;
    private final UpdateProjectStatusUseCase updateProjectStatusUseCase;
    private final PlanEntitlementGuard planEntitlementGuard;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final ObjectMapper objectMapper;
    private final ProjectRepositoryPort projectRepositoryPort;
    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${a8s.orchestrator.base-url:http://localhost:20266}")
    private String orchestratorServiceUrl;

    @Value("${a8s.platform.default-domain:seang.shop}")
    private String defaultPlatformDomain;

    public record DeployMonolithRequest(
            String userId,
            UUID workspaceId,
            String projectName,
            String repoUrl,
            String repoFullName,
            String branch,
            String rootDirectory,
            String framework,
            Integer appPort,
            String targetClusterId,
            String platformDomain,
            String architectureType,
            Boolean autoDeployEnabled,
            List<Map<String, Object>> envVars,
            Boolean enableSonarQubeScan,
            Boolean enableTrivyScan,
            Boolean uploadDefectDojo
    ) {}

    @PostMapping("/deploy")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> deployMonolith(
            @RequestBody DeployMonolithRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        UUID callerUserId = TenantSecurityUtils.resolveCallerUserId(authentication);
        UUID ownerUserUuid = callerUserId != null ? callerUserId : tryParseUuid(request.userId());
        if (ownerUserUuid == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("message", "Authenticated user identity is required."));
        }

        String projectName = StringUtils.hasText(request.projectName())
                ? request.projectName().trim()
                : "monolith-app";

        WorkspaceAggregate workspace = resolveOrCreateWorkspace(request.workspaceId(), ownerUserUuid, authentication);

        // Checked before anything is created, so a refused deployment leaves nothing behind.
        String workspaceName = StringUtils.hasText(workspace.getNamespace())
                ? workspace.getNamespace().trim()
                : workspace.getId().toString();
        Optional<String> refusal = workspaceOwnershipGuard.findDeploymentRefusal(
                workspaceName, request.targetClusterId(), authentication);
        if (refusal.isPresent()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", refusal.get()));
        }

        List<ProjectAggregate> workspaceProjects = getProjectUseCase.getProjectsByWorkspaceId(workspace.getId());
        List<ProjectAggregate> sameName = ProjectNames.sharing(workspaceProjects, projectName, null);
        // Trying again after a failed build continues with that project instead of adding a second one.
        ProjectAggregate retried = sameName.size() == 1 && isRetry(sameName.getFirst(), request, ownerUserUuid)
                ? sameName.getFirst()
                : null;
        if (!sameName.isEmpty() && retried == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ProjectNames.TAKEN));
        }

        int maxProjects = planEntitlementGuard.getLimit(authentication, "maxProjects", 10);
        if (maxProjects > 0 && retried == null) {
            int currentCount = workspaceProjects.size();
            if (currentCount >= maxProjects) {
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                        "message", "Project limit reached for your plan (" + maxProjects + " projects).",
                        "maxProjects", maxProjects
                ));
            }
        }

        String repoUrl = StringUtils.hasText(request.repoUrl()) ? request.repoUrl().trim() : "";
        String repoProvider = repoUrl.toLowerCase(Locale.ROOT).contains("gitlab") ? "GITLAB" : "GITHUB";
        String branch = StringUtils.hasText(request.branch()) ? request.branch().trim() : "main";
        int appPort = request.appPort() != null && request.appPort() > 0 ? request.appPort() : 3000;

        ProjectAggregate created = retried != null
                ? updateForRetry(retried, branch, request.framework(), appPort)
                : createProjectUseCase.createProject(
                new CreateProjectUseCase.CreateProjectCommand(
                        workspace.getId(),
                        ownerUserUuid,
                        projectName,
                        "MONOLITHIC",
                        repoUrl,
                        request.repoFullName(),
                        repoProvider,
                        branch,
                        request.framework(),
                        appPort,
                        Boolean.TRUE.equals(request.autoDeployEnabled())
                )
        );

        UUID parsedClusterId = tryParseUuid(request.targetClusterId());
        String targetCluster = parsedClusterId != null
                ? "cluster-" + parsedClusterId
                : (StringUtils.hasText(request.targetClusterId()) ? request.targetClusterId().trim() : "");

        String envJson = "[]";
        if (request.envVars() != null && !request.envVars().isEmpty()) {
            try {
                envJson = objectMapper.writeValueAsString(request.envVars());
            } catch (Exception ignored) {
                envJson = "[]";
            }
        }

        String effectiveDomain = StringUtils.hasText(request.platformDomain())
                ? request.platformDomain().trim()
                : defaultPlatformDomain;
        if (targetCluster.startsWith("cluster-")
                && !effectiveDomain.toLowerCase(Locale.ROOT).startsWith("c-")) {
            String rawClusterId = targetCluster.substring("cluster-".length()).replace("-", "");
            if (rawClusterId.length() >= 8) {
                effectiveDomain = "c-" + rawClusterId.substring(0, 8) + "." + effectiveDomain;
            }
        }
        String workspaceNs = StringUtils.hasText(workspace.getNamespace())
                ? workspace.getNamespace().trim()
                : workspace.getId().toString();
        String hostLabel = (projectName + "-" + workspaceNs)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("^-+|-+$", "")
                .replaceAll("-{2,}", "-");
        if (hostLabel.length() > 63) {
            hostLabel = hostLabel.substring(0, 63).replaceAll("-+$", "");
        }
        String expectedDeployUrl = "https://" + hostLabel + "." + effectiveDomain;
        try {
            updateProjectStatusUseCase.updateProjectStatus(created.getId(), "DEPLOYING", expectedDeployUrl);
        } catch (Exception ex) {
            log.debug("Could not pre-save deployUrl for monolith project {}: {}", created.getId(), ex.getMessage());
        }

        Map<String, Object> orchestratorBody = new LinkedHashMap<>();
        orchestratorBody.put("projectId", created.getId());
        orchestratorBody.put("clusterId", parsedClusterId);
        orchestratorBody.put("userId", ownerUserUuid.toString());
        orchestratorBody.put("workspaceId", workspaceNs);
        orchestratorBody.put("projectName", projectName);
        orchestratorBody.put("repoUrl", repoUrl);
        orchestratorBody.put("branch", branch);
        orchestratorBody.put("rootDirectory", StringUtils.hasText(request.rootDirectory()) ? request.rootDirectory().trim() : ".");
        orchestratorBody.put("appPort", appPort);
        orchestratorBody.put("platformDomain", effectiveDomain);
        orchestratorBody.put("gitopsBranch", "main");
        orchestratorBody.put("targetCluster", targetCluster);
        orchestratorBody.put("envJson", envJson);
        orchestratorBody.put("enableSonarQubeScan", request.enableSonarQubeScan() == null || Boolean.TRUE.equals(request.enableSonarQubeScan()));
        orchestratorBody.put("enableTrivyScan", request.enableTrivyScan() == null || Boolean.TRUE.equals(request.enableTrivyScan()));
        orchestratorBody.put("uploadDefectDojo", request.uploadDefectDojo() == null || Boolean.TRUE.equals(request.uploadDefectDojo()));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (StringUtils.hasText(authHeader)) {
            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", created.getId().toString());
        response.put("projectId", created.getId().toString());
        response.put("name", created.getName());
        response.put("projectName", created.getName());
        response.put("workspaceId", workspace.getId().toString());
        response.put("workspaceNamespace", workspaceNs);
        response.put("targetCluster", targetCluster);
        response.put("deployUrl", expectedDeployUrl);
        response.put("jenkinsJobName", "monolith-deploy-pipeline");

        try {
            String url = orchestratorServiceUrl.replaceAll("/+$", "") + "/api/v1/pipelines/monolithic/deploy";
            ResponseEntity<Map> orchResp = restTemplate.exchange(
                    url, HttpMethod.POST, new HttpEntity<>(orchestratorBody, headers), Map.class);
            if (orchResp.getBody() != null) {
                response.putAll(orchResp.getBody());
            }
            if (Boolean.FALSE.equals(response.get("triggered"))) {
                markFailed(created.getId());
            }
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
        } catch (Exception ex) {
            log.error("Failed to dispatch monolith deploy for project '{}': {}", projectName, ex.getMessage());
            markFailed(created.getId());
            response.put("triggered", false);
            response.put("status", "FAILED");
            response.put("message", "The deployment could not be started, so nothing was installed. "
                    + "The build server may be unavailable. Please try again in a few minutes.");
            // Not 502: Cloudflare replaces that answer with its own page, and the message would be lost.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(response);
        }
    }

    /** The same app of the same person, which is not running yet. */
    private static boolean isRetry(ProjectAggregate existing, DeployMonolithRequest request, UUID ownerUserUuid) {
        String repository = repositoryKey(request.repoUrl());
        return "MONOLITHIC".equalsIgnoreCase(existing.getArchitectureType())
                && ownerUserUuid.equals(existing.getUserUuid())
                && !repository.isEmpty()
                && repository.equals(repositoryKey(existing.getRepoUrl()))
                && !"DEPLOYED".equalsIgnoreCase(existing.getStatus())
                && !"RUNNING".equalsIgnoreCase(existing.getStatus());
    }

    private static String repositoryKey(String repoUrl) {
        return repoUrl == null ? "" : repoUrl.trim().toLowerCase(Locale.ROOT).replaceAll("(\\.git)?/*$", "");
    }

    private ProjectAggregate updateForRetry(ProjectAggregate project, String branch, String framework, int appPort) {
        project.setBranch(branch);
        if (StringUtils.hasText(framework)) {
            project.setFramework(framework);
        }
        project.setAppPort(appPort);
        project.setUpdatedAt(java.time.Instant.now());
        return projectRepositoryPort.save(project);
    }

    /** No build will ever report back, so without this the project would stay "deploying" for good. */
    private void markFailed(UUID projectId) {
        try {
            updateProjectStatusUseCase.updateProjectStatus(projectId, "FAILED", null);
        } catch (Exception ex) {
            log.warn("Could not mark project {} as failed: {}", projectId, ex.getMessage());
        }
    }

    private WorkspaceAggregate resolveOrCreateWorkspace(UUID requestedWorkspaceId, UUID ownerUserUuid, Authentication auth) {
        if (requestedWorkspaceId != null) {
            Optional<WorkspaceAggregate> byId = getWorkspaceUseCase.getWorkspaceById(requestedWorkspaceId);
            if (byId.isPresent()) return byId.get();
        }
        List<WorkspaceAggregate> existing = getWorkspaceUseCase.getWorkspacesByUserUuid(ownerUserUuid);
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        String username = "user";
        if (auth != null && auth.getPrincipal() instanceof Jwt jwt) {
            String pref = jwt.getClaimAsString("preferred_username");
            if (StringUtils.hasText(pref)) {
                username = pref.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-");
            }
        }
        String shortId = ownerUserUuid.toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
        String ns = "ws-" + username + "-" + shortId;
        return createWorkspaceUseCase.createWorkspace(
                new CreateWorkspaceUseCase.CreateWorkspaceCommand(
                        ownerUserUuid, username + "'s Workspace", ns, SubscriptionTier.FREE
                )
        );
    }

    private UUID tryParseUuid(String raw) {
        if (!StringUtils.hasText(raw)) return null;
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.service.ProjectDeploySettings;
import co.istad.workspace.application.service.ProjectDeploySettingsService;
import co.istad.workspace.application.service.ProjectNames;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.domain.enums.SubscriptionTier;
import co.istad.workspace.service.port.input.CreateProjectUseCase;
import co.istad.workspace.service.port.input.CreateWorkspaceUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import co.istad.workspace.service.port.output.ProjectRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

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
    private final PlanEntitlementGuard planEntitlementGuard;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final ProjectRepositoryPort projectRepositoryPort;
    private final ProjectDeploySettingsService settingsService;
    private final MonolithBuildStarter buildStarter;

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

    /** The sites Jenkins may download projects from. An own GitLab server is added here. */
    @org.springframework.beans.factory.annotation.Value("${a8s.git.allowed-hosts:github.com,gitlab.com}")
    private List<String> allowedGitHosts = List.of("github.com", "gitlab.com");

    @PostMapping("/deploy")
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

        if (StringUtils.hasText(request.repoUrl()) && !isAllowedRepository(request.repoUrl().trim())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "message", "Only repositories on " + String.join(" and ", allowedGitHosts) + " can be deployed."));
        }

        String projectName = StringUtils.hasText(request.projectName())
                ? request.projectName().trim()
                : "monolith-app";

        WorkspaceAggregate workspace = resolveOrCreateWorkspace(request.workspaceId(), ownerUserUuid, authentication);

        // Checked before anything is created, so a refused deployment leaves nothing behind.
        String workspaceName = MonolithBuildStarter.namespaceOf(workspace);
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

        // Settings entered on the project's page earlier still count. The ones in this request win.
        ProjectDeploySettings settings = new ProjectDeploySettings(
                StringUtils.hasText(request.targetClusterId()) ? request.targetClusterId().trim() : "",
                request.platformDomain(), request.rootDirectory(),
                request.enableSonarQubeScan(), request.enableTrivyScan(), request.uploadDefectDojo(),
                ProjectDeploySettings.merge(
                        settingsService.find(created.getId()).map(ProjectDeploySettings::envVars).orElse(List.of()),
                        readEnvVars(request.envVars())));
        try {
            settingsService.save(created.getId(), settings);
        } catch (Exception ex) {
            log.error("The settings of project {} could not be kept for later deployments", created.getId(), ex);
        }
        return buildStarter.start(created, workspace, settings, authHeader);
    }

    /** Anyone can send any address, and Jenkins would open it from inside the platform's own network. */
    private boolean isAllowedRepository(String repoUrl) {
        try {
            java.net.URI uri = new java.net.URI(repoUrl);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getPort() == -1
                    && allowedGitHosts.stream().anyMatch(host -> host.trim().equalsIgnoreCase(uri.getHost()));
        } catch (java.net.URISyntaxException ex) {
            return false;
        }
    }

    private static List<ProjectDeploySettings.EnvVar> readEnvVars(List<Map<String, Object>> envVars) {
        return envVars == null ? List.of() : envVars.stream()
                .filter(entry -> entry != null && entry.get("name") != null && StringUtils.hasText(entry.get("name").toString()))
                .map(entry -> new ProjectDeploySettings.EnvVar(
                        entry.get("name").toString(),
                        entry.get("value") != null ? entry.get("value").toString() : "",
                        Boolean.TRUE.equals(entry.get("secret"))))
                .toList();
    }

    /** The same app of the same person, which is not running yet. */
    private static boolean isRetry(ProjectAggregate existing, DeployMonolithRequest request, UUID ownerUserUuid) {
        String repository = repositoryKey(request.repoUrl());
        return "MONOLITHIC".equalsIgnoreCase(existing.getArchitectureType())
                && ownerUserUuid.equals(existing.getUserUuid())
                && !repository.isEmpty()
                && repository.equals(repositoryKey(existing.getRepoUrl()))
                && !MonolithBuildStarter.isLive(existing);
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

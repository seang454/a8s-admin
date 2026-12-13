package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.workspace.application.dto.CreateProjectRequest;
import co.istad.workspace.application.dto.ProjectResponse;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.service.port.input.CreateProjectUseCase;
import co.istad.workspace.service.port.input.DeleteProjectUseCase;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.UpdateProjectStatusUseCase;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/projects", "/api/v1/projects/live", "/api/v1/projects/monolithic"})
@RequiredArgsConstructor
public class ProjectCommandController {

    private final CreateProjectUseCase createProjectUseCase;
    private final DeleteProjectUseCase deleteProjectUseCase;
    private final UpdateProjectStatusUseCase updateProjectStatusUseCase;
    private final GetProjectUseCase getProjectUseCase;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final PlanEntitlementGuard planEntitlementGuard;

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
        int maxProjects = planEntitlementGuard.getLimit(authentication, "maxProjects", 3);
        if (maxProjects > 0) {
            int currentCount = getProjectUseCase.getProjectsByWorkspaceId(request.workspaceId()).size();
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

    @GetMapping("/{id}/environment")
    public ResponseEntity<Map<String, String>> getProjectEnvironment(@PathVariable UUID id) {
        return ResponseEntity.ok(Map.of("PORT", "8080", "NODE_ENV", "production"));
    }

    @PutMapping("/{id}/environment")
    public ResponseEntity<Map<String, Object>> updateProjectEnvironment(
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> envVars) {
        return ResponseEntity.ok(Map.of("status", "UPDATED", "projectId", id));
    }

    @GetMapping("/{id}/releases")
    public ResponseEntity<List<Map<String, Object>>> getProjectReleases(@PathVariable UUID id) {
        return ResponseEntity.ok(List.of(
                Map.of("id", UUID.randomUUID().toString(), "version", "v1.0.0", "status", "DEPLOYED", "commit", "main")
        ));
    }

    @PostMapping({"/{id}/sync", "/{id}/redeploy"})
    public ResponseEntity<Map<String, Object>> syncOrRedeployProject(@PathVariable UUID id) {
        return ResponseEntity.ok(Map.of("status", "TRIGGERED", "projectId", id, "buildNumber", 1));
    }

    @GetMapping("/{id}/runtime-pods")
    public ResponseEntity<List<Map<String, Object>>> getRuntimePods(@PathVariable UUID id) {
        return ResponseEntity.ok(List.of(
                Map.of("name", "pod-" + id.toString().substring(0, 8), "status", "Running", "ready", true)
        ));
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
            Authentication authentication
    ) {
        return getProjectUseCase.getProjectById(id)
                .map(project -> {
                    if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<Map<String, Object>>build();
                    }
                    deleteProjectUseCase.deleteProject(id);
                    return ResponseEntity.ok(Map.<String, Object>of(
                            "projectId", id.toString(),
                            "deleted", true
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

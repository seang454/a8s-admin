package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.dto.DatabaseDeploymentResponse;
import co.istad.dbaas.application.dto.DeployDatabaseRequest;
import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
import co.istad.dbaas.service.DatabaseAlreadyExistsException;
import co.istad.dbaas.service.port.input.DeployDatabaseUseCase;
import co.istad.dbaas.service.port.input.GetDatabaseDeploymentUseCase;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping({"/api/v1/databases", "/api/v1/database-deployments"})
@RequiredArgsConstructor
@Slf4j
public class DatabaseDeploymentController {

    private final DeployDatabaseUseCase deployDatabaseUseCase;
    private final GetDatabaseDeploymentUseCase getDatabaseDeploymentUseCase;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final PlanEntitlementGuard planEntitlementGuard;

    @Autowired(required = false)
    private GitOpsDbClusterUseCase gitOpsDbClusterUseCase;

    @PostMapping
    public ResponseEntity<?> deployDatabase(
            @Valid @RequestBody DeployDatabaseRequest request,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessWorkspace(request.workspaceId(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String topology = request.topology() != null ? request.topology().toString().toUpperCase() : "SINGLE";
        boolean isCluster = topology.contains("CLUSTER") || topology.contains("HA") || topology.contains("REPLICA");
        if (isCluster) {
            if (!planEntitlementGuard.hasFeature(authentication, "DATABASE_CLUSTER")) {
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                        "message", "HA Database Cluster deployments require the Premium plan. Upgrade your workspace to continue.",
                        "requiredPlan", "PREMIUM"
                ));
            }
        } else if (!planEntitlementGuard.hasFeature(authentication, "SINGLE_DATABASE_BASIC")) {
            return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                    "message", "Database deployments require the Education, Plus, Pro, or Premium plan. Free plan supports Monolithic deployments only.",
                    "requiredPlan", "EDUCATION"
            ));
        }
        // Route multi-cluster deployments via argocd-agent GitOps when targetClusterId/Name is provided
        String targetCluster = StringUtils.hasText(request.targetClusterName())
                ? request.targetClusterName().trim()
                : (StringUtils.hasText(request.targetClusterId()) ? request.targetClusterId().trim() : "");
        boolean useGitOps = gitOpsDbClusterUseCase != null && StringUtils.hasText(targetCluster);
        if (useGitOps && !workspaceOwnershipGuard.canUseCluster(targetCluster, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "message", "You cannot deploy to this cluster. Choose one of your own clusters or a shared one."));
        }
        if (StringUtils.hasText(request.workspaceNamespace())
                && !workspaceOwnershipGuard.canAccessNamespace(request.workspaceNamespace().trim(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "message", "You do not have access to this workspace namespace."));
        }

        DeployDatabaseUseCase.DeployDatabaseCommand command = new DeployDatabaseUseCase.DeployDatabaseCommand(
                request.workspaceId(),
                request.name(),
                request.engine(),
                request.version(),
                request.topology(),
                request.profile(),
                request.storageSize(),
                useGitOps
        );
        DatabaseDeploymentAggregate aggregate = deployDatabaseUseCase.deployDatabase(command);

        if (useGitOps) {
            try {
                String ns = StringUtils.hasText(request.workspaceNamespace())
                        ? request.workspaceNamespace().trim()
                        : resolveNamespace(request.workspaceId(), authentication);
                Map<String, Object> dbPayload = new LinkedHashMap<>();
                dbPayload.put("deploymentId", aggregate.getId() != null ? aggregate.getId().toString() : null);
                dbPayload.put("releaseName", request.name());
                dbPayload.put("targetClusterId", request.targetClusterId());
                dbPayload.put("targetClusterName", targetCluster);
                Map<String, Object> dbSpec = new LinkedHashMap<>();
                dbSpec.put("engine", request.engine() != null ? request.engine().name() : "POSTGRESQL");
                dbSpec.put("version", request.version());
                dbSpec.put("instances", isCluster ? 3 : 1);
                dbSpec.put("storageSize", request.storageSize());
                dbSpec.put("profile", request.profile().name());
                dbSpec.put("databaseName", StringUtils.hasText(request.databaseName())
                        ? request.databaseName().trim()
                        : request.name().replaceAll("[^a-zA-Z0-9_]", "_"));
                if (StringUtils.hasText(request.username())) {
                    dbSpec.put("username", request.username().trim());
                }
                if (StringUtils.hasText(request.password())) {
                    dbSpec.put("password", request.password());
                }
                dbPayload.put("database", dbSpec);

                if (isCluster) {
                    gitOpsDbClusterUseCase.deployClusterDatabase(ns, dbPayload);
                } else {
                    gitOpsDbClusterUseCase.deploySingleDatabase(ns, dbPayload);
                }
                log.info("Dispatched multi-cluster GitOps deployment for {} database '{}' to cluster '{}'",
                        isCluster ? "HA" : "SINGLE", request.name(), targetCluster);
            } catch (Exception ex) {
                // Without its GitOps file the database will never exist, so do not keep a record of it.
                log.error("GitOps deployment of database '{}' failed: {}", request.name(), ex.getMessage(), ex);
                deployDatabaseUseCase.deleteDatabase(aggregate.getId());
                if (ex instanceof IllegalArgumentException) {
                    return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
                }
                if (ex instanceof DatabaseAlreadyExistsException) {
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ex.getMessage()));
                }
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                        "message", "The database was not created because its configuration could not be saved to the GitOps repository. Please try again."));
            }
        }

        return ResponseEntity.status(HttpStatus.CREATED).body(DatabaseDeploymentResponse.from(aggregate));
    }

    @GetMapping("/{id}")
    public ResponseEntity<DatabaseDeploymentResponse> getDatabaseById(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        return getDatabaseDeploymentUseCase.getDatabaseById(id)
                .map(db -> {
                    if (!workspaceOwnershipGuard.canAccessWorkspace(db.getWorkspaceId(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<DatabaseDeploymentResponse>build();
                    }
                    return ResponseEntity.ok(DatabaseDeploymentResponse.from(db));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/workspace/{workspaceId}")
    public ResponseEntity<List<DatabaseDeploymentResponse>> getDatabasesByWorkspace(
            @PathVariable UUID workspaceId,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessWorkspace(workspaceId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        List<DatabaseDeploymentResponse> responses = getDatabaseDeploymentUseCase.getDatabasesByWorkspaceId(workspaceId)
                .stream()
                .map(DatabaseDeploymentResponse::from)
                .collect(Collectors.toList());
        return ResponseEntity.ok(responses);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteDatabase(
            @PathVariable UUID id,
            @RequestParam(required = false) String targetClusterName,
            @RequestParam(required = false) String workspaceNamespace,
            Authentication authentication
    ) {
        return getDatabaseDeploymentUseCase.getDatabaseById(id)
                .map(db -> {
                    if (!workspaceOwnershipGuard.canAccessWorkspace(db.getWorkspaceId(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                    }

                    if (StringUtils.hasText(workspaceNamespace)
                            && !workspaceOwnershipGuard.canAccessNamespace(workspaceNamespace.trim(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                    }

                    Map<String, Object> gitopsResult = Map.of("gitopsDeleted", false);
                    if (gitOpsDbClusterUseCase != null) {
                        try {
                            String ns = StringUtils.hasText(workspaceNamespace)
                                    ? workspaceNamespace.trim()
                                    : resolveNamespace(db.getWorkspaceId(), authentication);
                            String engine = db.getEngine() != null ? db.getEngine().name() : "POSTGRESQL";
                            gitopsResult = gitOpsDbClusterUseCase.deleteDatabaseDeployment(
                                    id.toString(),
                                    ns,
                                    db.getName(),
                                    engine,
                                    targetClusterName
                            );
                            log.info("Dispatched GitOps delete for database '{}' (id={}): {}",
                                    db.getName(), id, gitopsResult);
                        } catch (Exception ex) {
                            log.error("GitOps delete for database '{}' failed, keeping its record: {}",
                                    db.getName(), ex.getMessage(), ex);
                            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                                    "message", "The database was not deleted because it could not be removed from the GitOps repository. Please try again."));
                        }
                    }

                    deployDatabaseUseCase.deleteDatabase(id);

                    Map<String, Object> response = new LinkedHashMap<>();
                    response.put("id", id);
                    response.put("name", db.getName());
                    response.put("status", "DELETED");
                    response.putAll(gitopsResult);
                    return ResponseEntity.ok(response);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    private String resolveNamespace(UUID workspaceId, Authentication authentication) {
        return workspaceOwnershipGuard.findNamespace(workspaceId, authentication)
                .orElseGet(() -> "ws-" + workspaceId.toString().replace("-", "").substring(0, 8));
    }
}

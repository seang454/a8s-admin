package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.dto.DatabaseDeploymentResponse;
import co.istad.dbaas.application.dto.DeployDatabaseRequest;
import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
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
        DeployDatabaseUseCase.DeployDatabaseCommand command = new DeployDatabaseUseCase.DeployDatabaseCommand(
                request.workspaceId(),
                request.name(),
                request.engine(),
                request.version(),
                request.topology(),
                request.profile(),
                request.storageSize()
        );
        DatabaseDeploymentAggregate aggregate = deployDatabaseUseCase.deployDatabase(command);

        // Route multi-cluster Single Database deployments via argocd-agent GitOps when targetClusterId/Name is provided
        String targetCluster = StringUtils.hasText(request.targetClusterName())
                ? request.targetClusterName().trim()
                : (StringUtils.hasText(request.targetClusterId()) ? request.targetClusterId().trim() : "");
        if (gitOpsDbClusterUseCase != null && StringUtils.hasText(targetCluster)) {
            try {
                String ns = StringUtils.hasText(request.workspaceNamespace())
                        ? request.workspaceNamespace().trim()
                        : "ws-" + request.workspaceId().toString().replace("-", "").substring(0, 8);
                Map<String, Object> dbPayload = new LinkedHashMap<>();
                dbPayload.put("releaseName", request.name());
                dbPayload.put("targetClusterId", request.targetClusterId());
                dbPayload.put("targetClusterName", targetCluster);
                Map<String, Object> dbSpec = new LinkedHashMap<>();
                dbSpec.put("engine", request.engine() != null ? request.engine().name() : "POSTGRESQL");
                dbSpec.put("instances", isCluster ? 3 : 1);
                dbSpec.put("storageSize", request.storageSize());
                dbSpec.put("databaseName", request.name().replaceAll("[^a-zA-Z0-9_]", "_"));
                dbPayload.put("database", dbSpec);
                gitOpsDbClusterUseCase.deployClusterDatabase(ns, dbPayload);
                log.info("Dispatched multi-cluster GitOps deployment for {} database '{}' to cluster '{}'",
                        isCluster ? "HA" : "SINGLE", request.name(), targetCluster);
            } catch (Exception ex) {
                log.warn("Multi-cluster GitOps dispatch for database '{}' failed (non-blocking): {}",
                        request.name(), ex.getMessage());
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
}

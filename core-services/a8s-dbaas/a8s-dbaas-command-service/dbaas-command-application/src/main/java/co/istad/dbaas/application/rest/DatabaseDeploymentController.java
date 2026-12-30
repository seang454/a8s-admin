package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.dto.DatabaseDeploymentResponse;
import co.istad.dbaas.application.dto.DeployDatabaseRequest;
import co.istad.dbaas.application.service.DatabaseDiskService;
import co.istad.dbaas.application.service.DatabaseRuntimeService;
import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
import co.istad.dbaas.domain.enums.DatabaseStatus;
import co.istad.dbaas.service.DatabaseAlreadyExistsException;
import co.istad.dbaas.service.port.input.DeployDatabaseUseCase;
import co.istad.dbaas.service.port.input.GetDatabaseDeploymentUseCase;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping({"/api/v1/databases", "/api/v1/database-deployments"})
@RequiredArgsConstructor
@Slf4j
public class DatabaseDeploymentController {

    static final String NO_SHARED_CLUSTER =
            "No shared cluster is available right now. Choose one of your own clusters, or try again later.";

    private final DeployDatabaseUseCase deployDatabaseUseCase;
    private final GetDatabaseDeploymentUseCase getDatabaseDeploymentUseCase;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final PlanEntitlementGuard planEntitlementGuard;
    private final DatabaseRuntimeService runtimeService;
    private final DatabaseDiskService disks;

    @Autowired(required = false)
    private GitOpsDbClusterUseCase gitOpsDbClusterUseCase;

    @PostMapping
    public ResponseEntity<?> deployDatabase(
            @Valid @RequestBody DeployDatabaseRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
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
        if (gitOpsDbClusterUseCase != null && targetCluster.isEmpty()) {
            targetCluster = workspaceOwnershipGuard.findSharedCluster(authentication).orElse("");
            if (targetCluster.isEmpty()) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", NO_SHARED_CLUSTER));
            }
        }
        boolean useGitOps = gitOpsDbClusterUseCase != null;
        if (useGitOps && !workspaceOwnershipGuard.canUseCluster(targetCluster, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "message", "You cannot deploy to this cluster. Choose one of your own clusters or a shared one."));
        }
        if (StringUtils.hasText(request.workspaceNamespace())
                && !workspaceOwnershipGuard.canAccessNamespace(request.workspaceNamespace().trim(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "message", "You do not have access to this workspace namespace."));
        }

        if (useGitOps) {
            String namespace = StringUtils.hasText(request.workspaceNamespace())
                    ? request.workspaceNamespace().trim() : resolveNamespace(request.workspaceId(), authentication);
            Optional<String> obstacle = gitOpsDbClusterUseCase.findPlacement(isCluster, namespace, Map.of(
                    "releaseName", request.name(), "targetClusterName", targetCluster,
                    "database", Map.of("engine", request.engine() != null ? request.engine().name() : "POSTGRESQL")
            )).flatMap(place -> disks.findObstacle(place, authHeader));
            if (obstacle.isPresent()) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", obstacle.get()));
            }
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
                dbPayload.put("externalAccess", Boolean.TRUE.equals(request.externalAccess()));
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

        Map<String, Object> details = detailsOf(aggregate);
        // Just asked for, so there is nothing to see on the cluster yet.
        return ResponseEntity.status(HttpStatus.CREATED).body(DatabaseDeploymentResponse.from(
                aggregate, details, runtimeService.read(details, List.of(), Instant.now()), null));
    }

    /** How many more databases with a port of their own can be public, and whether the caller opens those ports. */
    @GetMapping("/public-ports")
    public ResponseEntity<?> getPublicPorts(@RequestParam(required = false) String targetCluster, Authentication authentication) {
        if (!StringUtils.hasText(targetCluster)) {
            targetCluster = workspaceOwnershipGuard.findSharedCluster(authentication).orElse(null);
        }
        if (targetCluster == null || gitOpsDbClusterUseCase == null) {
            return ResponseEntity.notFound().build();
        }
        if (!workspaceOwnershipGuard.canUseCluster(targetCluster, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        GitOpsDbClusterUseCase.PublicPorts ports = gitOpsDbClusterUseCase.findPublicPorts(targetCluster);
        return ResponseEntity.ok(Map.of(
                "first", ports.first(),
                "last", ports.last(),
                "free", ports.free(),
                "ownCluster", workspaceOwnershipGuard.ownsCluster(targetCluster.trim().replaceFirst("^cluster-", ""), authentication)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<DatabaseDeploymentResponse> getDatabaseById(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        return getDatabaseDeploymentUseCase.getDatabaseById(id)
                .map(db -> {
                    if (!workspaceOwnershipGuard.canAccessWorkspace(db.getWorkspaceId(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<DatabaseDeploymentResponse>build();
                    }
                    Map<String, Object> details = detailsOf(db);
                    DatabaseRuntimeService.Runtime runtime = runtimeService.read(details, podsFor(details, authHeader), Instant.now());
                    Boolean publicReady = null;
                    if (details.get("externalHost") instanceof String host && details.get("externalPort") instanceof Number port) {
                        publicReady = runtime.state() == DatabaseRuntimeService.State.RUNNING
                                && runtimeService.acceptsPublicConnections(host, port.intValue(), String.valueOf(details.get("engine")));
                    }
                    return ResponseEntity.ok(DatabaseDeploymentResponse.from(db, details, runtime, publicReady));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/workspace/{workspaceId}")
    public ResponseEntity<List<DatabaseDeploymentResponse>> getDatabasesByWorkspace(
            @PathVariable UUID workspaceId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessWorkspace(workspaceId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        // All databases of a workspace usually share one namespace, so it is asked for only once.
        Map<List<Object>, List<Map<String, Object>>> podsByNamespace = new HashMap<>();
        List<DatabaseDeploymentResponse> responses = getDatabaseDeploymentUseCase.getDatabasesByWorkspaceId(workspaceId)
                .stream()
                .filter(db -> db.getStatus() != DatabaseStatus.TERMINATED)
                .map(db -> {
                    Map<String, Object> details = detailsOf(db);
                    List<Object> key = Arrays.asList(details.get("targetClusterName"), details.get("namespace"));
                    if (!podsByNamespace.containsKey(key)) {
                        podsByNamespace.put(key, podsFor(details, authHeader));
                    }
                    return DatabaseDeploymentResponse.from(
                            db, details, runtimeService.read(details, podsByNamespace.get(key), Instant.now()), null);
                })
                .toList();
        return ResponseEntity.ok(responses);
    }

    private Map<String, Object> detailsOf(DatabaseDeploymentAggregate db) {
        return gitOpsDbClusterUseCase == null ? Map.of()
                : gitOpsDbClusterUseCase.findSingleDatabase(String.valueOf(db.getId())).orElse(Map.of());
    }

    private List<Map<String, Object>> podsFor(Map<String, Object> details, String authHeader) {
        return details.get("namespace") instanceof String namespace && details.get("targetClusterName") instanceof String cluster
                ? runtimeService.fetchPods(namespace, cluster, authHeader) : null;
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteDatabase(
            @PathVariable UUID id,
            @RequestParam(required = false) String targetClusterName,
            @RequestParam(required = false) String workspaceNamespace,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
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
                    response.remove("placement");
                    response.put("disksDeleted", disks.delete(gitopsResult, authHeader));
                    return ResponseEntity.ok(response);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    private String resolveNamespace(UUID workspaceId, Authentication authentication) {
        return workspaceOwnershipGuard.findNamespace(workspaceId, authentication)
                .orElseGet(() -> "ws-" + workspaceId.toString().replace("-", "").substring(0, 8));
    }
}

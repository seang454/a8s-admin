package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.service.DatabaseDiskService;
import co.istad.dbaas.application.service.DatabaseRuntimeService;
import co.istad.dbaas.application.service.DatabaseRuntimeService.State;
import co.istad.dbaas.service.DatabaseAlreadyExistsException;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Handles HA Database Cluster deployments from the A8S frontend by committing
 * per-cluster values.yaml files to db-cluster-gitops for Central Argo CD + argocd-agent.
 */
@RestController
@RequestMapping("/api/v1/cluster/namespaces/{namespace}")
@RequiredArgsConstructor
public class DbClusterGitOpsController {

    private final GitOpsDbClusterUseCase gitOpsDbClusterUseCase;
    private final PlanEntitlementGuard planEntitlementGuard;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final DatabaseRuntimeService runtimeService;
    private final DatabaseDiskService disks;

    @PostMapping("/cluster-deployments")
    public ResponseEntity<?> deployClusterDatabase(
            @PathVariable String namespace,
            @RequestBody Map<String, Object> payload,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessNamespace(namespace, authentication)) {
            return forbidden();
        }
        if (!planEntitlementGuard.hasFeature(authentication, "DATABASE_CLUSTER")) {
            return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                    "message", "HA Database Cluster deployments require the Premium plan. Upgrade your workspace to continue.",
                    "requiredPlan", "PREMIUM"
            ));
        }
        String targetCluster = gitOpsDbClusterUseCase.findTargetCluster(payload).orElse(null);
        if (targetCluster == null) {
            targetCluster = workspaceOwnershipGuard.findSharedCluster(authentication).orElse(null);
            if (targetCluster == null) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                        .body(Map.of("message", DatabaseDeploymentController.NO_SHARED_CLUSTER));
            }
            payload = new LinkedHashMap<>(payload);
            payload.put("targetClusterName", targetCluster);
        }
        if (!workspaceOwnershipGuard.canUseCluster(targetCluster, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "message", "You cannot deploy to this cluster. Choose one of your own clusters or a shared one."));
        }
        try {
            Optional<String> obstacle = gitOpsDbClusterUseCase.findPlacement(true, namespace, payload)
                    .flatMap(place -> disks.findObstacle(place, authHeader));
            if (obstacle.isPresent()) {
                return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", obstacle.get()));
            }
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(gitOpsDbClusterUseCase.deployClusterDatabase(namespace, payload));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage()));
        } catch (DatabaseAlreadyExistsException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", ex.getMessage()));
        }
    }

    @GetMapping("/clusters")
    public ResponseEntity<?> listClusters(
            @PathVariable String namespace,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessNamespace(namespace, authentication)) {
            return forbidden();
        }
        Map<String, List<Map<String, Object>>> podsByCluster = new HashMap<>();
        return ResponseEntity.ok(gitOpsDbClusterUseCase.listClusters(namespace).stream()
                .map(cluster -> {
                    String target = String.valueOf(cluster.get("targetClusterName"));
                    if (!podsByCluster.containsKey(target)) {
                        podsByCluster.put(target, podsFor(cluster, authHeader));
                    }
                    return withState(cluster, podsByCluster.get(target));
                })
                .toList());
    }

    private List<Map<String, Object>> podsFor(Map<String, Object> cluster, String authHeader) {
        return runtimeService.fetchPods(
                String.valueOf(cluster.get("namespace")), String.valueOf(cluster.get("targetClusterName")), authHeader);
    }

    /** What was saved when it was deployed, with the state the servers have now. */
    private Map<String, Object> withState(Map<String, Object> cluster, List<Map<String, Object>> pods) {
        DatabaseRuntimeService.ClusterRuntime found = runtimeService.readCluster(cluster, pods, Instant.now());
        Map<String, Object> shown = new LinkedHashMap<>(cluster);
        shown.put("status", found.runtime().state() == State.RUNNING ? "DEPLOYED" : found.runtime().state().name());
        shown.put("statusMessage", found.runtime().message());
        shown.put("statusReason", found.runtime().reason());
        shown.put("readyPods", found.readyServers());
        shown.put("totalPods", found.servers());
        return shown;
    }

    /** The frontend reads and deletes clusters under /clusters. */
    @GetMapping({"/clusters/{clusterId}", "/cluster-deployments/{clusterId}"})
    public ResponseEntity<?> getClusterDeployment(
            @PathVariable String namespace,
            @PathVariable String clusterId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessNamespace(namespace, authentication)) {
            return forbidden();
        }
        return ResponseEntity.of(gitOpsDbClusterUseCase.getCluster(namespace, clusterId).map(cluster -> {
            Map<String, Object> shown = withState(cluster, podsFor(cluster, authHeader));
            if (cluster.get("externalHost") instanceof String host && cluster.get("externalPort") instanceof Number port) {
                shown.put("publicReady", "DEPLOYED".equals(shown.get("status"))
                        && runtimeService.acceptsPublicConnections(host, port.intValue(), String.valueOf(cluster.get("engine"))));
            }
            return shown;
        }));
    }

    @DeleteMapping({"/clusters/{clusterId}", "/cluster-deployments/{clusterId}"})
    public ResponseEntity<?> deleteClusterDeployment(
            @PathVariable String namespace,
            @PathVariable String clusterId,
            @RequestParam(required = false) String targetClusterName,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessNamespace(namespace, authentication)) {
            return forbidden();
        }
        try {
            return ResponseEntity.of(gitOpsDbClusterUseCase.deleteClusterDatabase(namespace, clusterId, targetClusterName).map(deleted -> {
                Map<String, Object> shown = new LinkedHashMap<>(deleted);
                shown.remove("placement");
                shown.put("disksDeleted", disks.delete(deleted, authHeader));
                return shown;
            }));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                    "message", "The cluster was not deleted because it could not be removed from the GitOps repository. Please try again."));
        }
    }

    private static ResponseEntity<?> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                "message", "You do not have access to this workspace namespace."));
    }
}

package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.service.DatabaseAlreadyExistsException;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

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

    @PostMapping("/cluster-deployments")
    public ResponseEntity<?> deployClusterDatabase(
            @PathVariable String namespace,
            @RequestBody Map<String, Object> payload,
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
        // A missing cluster is reported by the deployment itself.
        String targetCluster = gitOpsDbClusterUseCase.findTargetCluster(payload).orElse(null);
        if (targetCluster != null && !workspaceOwnershipGuard.canUseCluster(targetCluster, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "message", "You cannot deploy to this cluster. Choose one of your own clusters or a shared one."));
        }
        try {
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
    public ResponseEntity<?> listClusters(@PathVariable String namespace, Authentication authentication) {
        if (!workspaceOwnershipGuard.canAccessNamespace(namespace, authentication)) {
            return forbidden();
        }
        return ResponseEntity.ok(gitOpsDbClusterUseCase.listClusters(namespace));
    }

    /** The frontend reads and deletes clusters under /clusters. */
    @GetMapping({"/clusters/{clusterId}", "/cluster-deployments/{clusterId}"})
    public ResponseEntity<?> getClusterDeployment(
            @PathVariable String namespace,
            @PathVariable String clusterId,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessNamespace(namespace, authentication)) {
            return forbidden();
        }
        return ResponseEntity.of(gitOpsDbClusterUseCase.getCluster(namespace, clusterId));
    }

    @DeleteMapping({"/clusters/{clusterId}", "/cluster-deployments/{clusterId}"})
    public ResponseEntity<?> deleteClusterDeployment(
            @PathVariable String namespace,
            @PathVariable String clusterId,
            @RequestParam(required = false) String targetClusterName,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessNamespace(namespace, authentication)) {
            return forbidden();
        }
        try {
            return ResponseEntity.of(gitOpsDbClusterUseCase.deleteClusterDatabase(namespace, clusterId, targetClusterName));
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

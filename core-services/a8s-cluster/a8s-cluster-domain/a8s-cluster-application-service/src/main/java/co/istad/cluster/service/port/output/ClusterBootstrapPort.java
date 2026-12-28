package co.istad.cluster.service.port.output;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.dto.ArgoCdAgentStatusInfo;
import co.istad.cluster.service.dto.ArgoCdPortForwardInfo;
import co.istad.cluster.service.dto.ClusterCleanupResult;
import co.istad.cluster.service.dto.ClusterCompatibilityReport;
import co.istad.cluster.service.dto.ClusterPreflightReport;
import co.istad.cluster.service.dto.ClusterRemovalPlan;
import co.istad.cluster.service.dto.LonghornPortForwardInfo;

import java.util.UUID;

public interface ClusterBootstrapPort {
    ClusterPreflightReport runPreflightSizing(ClusterAggregate cluster);
    ClusterCompatibilityReport inspectCompatibility(ClusterAggregate cluster);
    boolean executeIdempotentBootstrap(ClusterAggregate cluster, ClusterCompatibilityReport report);
    default void cancelBootstrap(UUID clusterId) {}
    default boolean isBootstrapCancelled(UUID clusterId) { return false; }
    /** Reads the cluster and says what removing it would delete. Changes nothing. */
    ClusterRemovalPlan planRemoval(ClusterAggregate cluster);
    /** Removes the tools A8S installed and checks they are gone. The agent stays while anything is left over. */
    ClusterCleanupResult removeInstalledTools(ClusterAggregate cluster, java.util.Set<String> confirmedTools,
                                              java.util.function.Consumer<String> logConsumer);
    /** @return false when the central Argo CD could not be reached */
    default boolean disconnectFromHub(ClusterAggregate cluster) { return true; }
    default LonghornPortForwardInfo startLonghornPortForward(ClusterAggregate cluster) {
        throw new UnsupportedOperationException("Longhorn port-forward not supported");
    }
    default void stopLonghornPortForward(UUID clusterId) {}
    default ArgoCdPortForwardInfo startArgoCdPortForward(ClusterAggregate cluster) {
        throw new UnsupportedOperationException("Argo CD port-forward not supported");
    }
    default void stopArgoCdPortForward(UUID clusterId) {}
    default ArgoCdAgentStatusInfo connectArgoCdAgent(ClusterAggregate cluster) {
        throw new UnsupportedOperationException("Argo CD agent enrollment not supported");
    }
    default ArgoCdAgentStatusInfo getArgoCdAgentStatus(ClusterAggregate cluster) {
        return new ArgoCdAgentStatusInfo(cluster.getId(), false, false, false, "NOT_CONNECTED", null, null, "Not supported");
    }
    default ArgoCdAgentStatusInfo disconnectArgoCdAgent(ClusterAggregate cluster) {
        return new ArgoCdAgentStatusInfo(cluster.getId(), false, false, false, "NOT_CONNECTED", null, null, "Not supported");
    }
    default void installSecurityAddons(ClusterAggregate cluster, boolean includeFalco, String runtimeAlertWebhookUrl) {
        installSecurityAddons(cluster, includeFalco, runtimeAlertWebhookUrl, null);
    }
    default void installSecurityAddons(ClusterAggregate cluster, boolean includeFalco, String runtimeAlertWebhookUrl, java.util.function.Consumer<String> logConsumer) {
        throw new UnsupportedOperationException("Security add-on installation not supported");
    }
    default void uninstallSecurityAddons(ClusterAggregate cluster, boolean removeKyverno, boolean removeFalco) {
        uninstallSecurityAddons(cluster, removeKyverno, removeFalco, null);
    }
    default void uninstallSecurityAddons(ClusterAggregate cluster, boolean removeKyverno, boolean removeFalco, java.util.function.Consumer<String> logConsumer) {
        throw new UnsupportedOperationException("Security add-on uninstallation not supported");
    }
    default java.util.Map<String, Object> inspectSecurityAddonsHealth(ClusterAggregate cluster) {
        return java.util.Map.of(
                "clusterId", cluster != null && cluster.getId() != null ? cluster.getId().toString() : "",
                "agentConnected", false,
                "policyEngine", java.util.Map.of("installed", false, "healthy", false, "ready", 0, "desired", 0, "status", "UNKNOWN"),
                "runtimeGuard", java.util.Map.of("installed", false, "healthy", false, "ready", 0, "desired", 0, "status", "UNKNOWN")
        );
    }
    default java.util.List<java.util.Map<String, Object>> fetchKyvernoPolicyReports(ClusterAggregate cluster) {
        return java.util.List.of();
    }
    default void syncRegistryPullSecrets(ClusterAggregate cluster) {
        // optional
    }
    /** Every public IPv4 address known for a cluster, the likeliest way in first. Not all of them have to accept visitors. */
    default java.util.Set<String> publicAddresses(ClusterAggregate cluster) {
        return java.util.Set.of();
    }
}

package co.istad.security.service.port.input;

import java.util.Map;

/**
 * Hexagonal Input Port for white-labeled Supply-Chain Image Signatures,
 * Kubernetes Pod Policy Compliance, and Runtime Intrusion Alerts.
 */
public interface SecurityPostureUseCase {

    Map<String, Object> getWorkspacePosture(String workspaceNamespace, String projectName);

    Map<String, Object> ingestRuntimeAlert(Map<String, Object> payload);

    Map<String, Object> ingestPolicyCompliance(Map<String, Object> payload);

    Map<String, Object> listRuntimeAlerts(String priority, String status, String namespace, String query, int limit);

    Map<String, Object> acknowledgeRuntimeAlert(String alertId, String actor);

    Map<String, Object> getClusterPolicyCompliance();

    Map<String, Object> requestClusterSecurityAddon(String workspaceNamespace, String clusterId, String clusterName, String clusterType, String actor, String requesterUserId, String requesterEmail);

    Map<String, Object> declineClusterSecurityRequest(String clusterId, String reason, String actor);

    Map<String, Object> listClusterSecurityAddons(String statusFilter, String query);

    Map<String, Object> dispatchClusterSecurityInstall(String clusterId, String clusterName, String clusterType, String workspaceNamespace, boolean includeFalco, String actor);

    Map<String, Object> reportAgentInstallResult(String clusterId, boolean success, String errorMessage, java.util.List<String> logs);

    Map<String, Object> toggleClusterSecurityClientAccess(String clusterId, boolean enabled, String actor);

    Map<String, Object> dispatchClusterSecurityUninstall(String clusterId, String actor);

    Map<String, Object> reportAgentUninstallResult(String clusterId, boolean success, String errorMessage, java.util.List<String> logs);
}

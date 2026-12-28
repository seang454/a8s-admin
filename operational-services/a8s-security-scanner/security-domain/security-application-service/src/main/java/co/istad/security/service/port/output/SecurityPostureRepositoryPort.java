package co.istad.security.service.port.output;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Hexagonal Output Port for persisting and querying Runtime Intrusion Alerts
 * and Cluster/Workspace Pod Policy Compliance Reports.
 */
public interface SecurityPostureRepositoryPort {

    Map<String, Object> saveRuntimeAlert(Map<String, Object> alert);

    List<Map<String, Object>> findAllRuntimeAlerts();

    Optional<Map<String, Object>> findRuntimeAlertById(String alertId);

    Map<String, Object> savePolicyCompliance(String namespace, Map<String, Object> report);

    Optional<Map<String, Object>> findPolicyComplianceByNamespace(String namespace);

    List<Map<String, Object>> findAllPolicyComplianceReports();

    Map<String, Object> saveClusterSecurityAddon(Map<String, Object> addon);

    Optional<Map<String, Object>> findClusterSecurityAddonByClusterId(String clusterId);

    Optional<Map<String, Object>> findClusterSecurityAddonByWorkspace(String workspaceNamespace);

    List<Map<String, Object>> findAllClusterSecurityAddons();

    void deleteClusterSecurityAddon(String clusterId);
}

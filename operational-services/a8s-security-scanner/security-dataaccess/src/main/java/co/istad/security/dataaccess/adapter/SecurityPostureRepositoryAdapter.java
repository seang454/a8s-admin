package co.istad.security.dataaccess.adapter;

import co.istad.security.dataaccess.document.ClusterSecurityAddonDocument;
import co.istad.security.dataaccess.document.PolicyComplianceReportDocument;
import co.istad.security.dataaccess.document.RuntimeSecurityAlertDocument;
import co.istad.security.dataaccess.repository.ClusterSecurityAddonMongoRepository;
import co.istad.security.dataaccess.repository.PolicyComplianceReportMongoRepository;
import co.istad.security.dataaccess.repository.RuntimeSecurityAlertMongoRepository;
import co.istad.security.service.port.output.SecurityPostureRepositoryPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;

@Component
@RequiredArgsConstructor
public class SecurityPostureRepositoryAdapter implements SecurityPostureRepositoryPort {

    private final RuntimeSecurityAlertMongoRepository alertRepository;
    private final PolicyComplianceReportMongoRepository policyRepository;
    private final ClusterSecurityAddonMongoRepository addonRepository;

    @Override
    public Map<String, Object> saveRuntimeAlert(Map<String, Object> alert) {
        RuntimeSecurityAlertDocument doc = RuntimeSecurityAlertDocument.builder()
                .id(str(alert.get("id")))
                .externalUuid(str(alert.get("externalUuid")))
                .priority(str(alert.get("priority")))
                .rule(str(alert.get("rule")))
                .output(str(alert.get("output")))
                .namespace(str(alert.get("namespace")))
                .podName(str(alert.get("podName")))
                .containerName(str(alert.get("containerName")))
                .hostname(str(alert.get("hostname")))
                .source(str(alert.get("source")))
                .status(str(alert.get("status")))
                .acknowledgedBy(str(alert.get("acknowledgedBy")))
                .acknowledgedAt(str(alert.get("acknowledgedAt")))
                .occurredAt(str(alert.get("occurredAt")))
                .createdAt(str(alert.get("createdAt")))
                .build();
        return toAlertMap(alertRepository.save(doc));
    }

    @Override
    public List<Map<String, Object>> findAllRuntimeAlerts() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (RuntimeSecurityAlertDocument doc : alertRepository.findAll()) {
            out.add(toAlertMap(doc));
        }
        return out;
    }

    @Override
    public Optional<Map<String, Object>> findRuntimeAlertById(String alertId) {
        return alertRepository.findById(alertId).map(this::toAlertMap);
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> savePolicyCompliance(String namespace, Map<String, Object> report) {
        String key = namespace == null || namespace.isBlank() ? "default" : namespace.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> policies = report.get("policies") instanceof List<?> list
                ? (List<Map<String, Object>>) list
                : List.of();
        PolicyComplianceReportDocument doc = PolicyComplianceReportDocument.builder()
                .id(key)
                .namespace(key)
                .clusterName(str(report.get("clusterName")))
                .enforcementMode(str(report.get("enforcementMode")))
                .passCount(toInt(report.get("passCount")))
                .failCount(toInt(report.get("failCount")))
                .warnCount(toInt(report.get("warnCount")))
                .errorCount(toInt(report.get("errorCount")))
                .skipCount(toInt(report.get("skipCount")))
                .policies(policies)
                .updatedAt(str(report.get("updatedAt")))
                .build();
        return toPolicyMap(policyRepository.save(doc));
    }

    @Override
    public Optional<Map<String, Object>> findPolicyComplianceByNamespace(String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return Optional.empty();
        }
        return policyRepository.findById(namespace.trim().toLowerCase(Locale.ROOT)).map(this::toPolicyMap);
    }

    @Override
    public List<Map<String, Object>> findAllPolicyComplianceReports() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (PolicyComplianceReportDocument doc : policyRepository.findAll()) {
            out.add(toPolicyMap(doc));
        }
        return out;
    }

    @Override
    public Map<String, Object> saveClusterSecurityAddon(Map<String, Object> addon) {
        ClusterSecurityAddonDocument doc = ClusterSecurityAddonDocument.builder()
                .clusterId(str(addon.get("clusterId")))
                .clusterName(str(addon.get("clusterName")))
                .clusterType(str(addon.get("clusterType")))
                .workspaceNamespace(str(addon.get("workspaceNamespace")))
                .status(str(addon.get("status")))
                .clientVisible(toBool(addon.get("clientVisible")))
                .kyvernoEnabled(toBool(addon.get("kyvernoEnabled")))
                .falcoEnabled(toBool(addon.get("falcoEnabled")))
                .requestedBy(str(addon.get("requestedBy")))
                .requestedByUserId(str(addon.get("requestedByUserId")))
                .requestedByEmail(str(addon.get("requestedByEmail")))
                .requestedAt(str(addon.get("requestedAt")))
                .declinedBy(str(addon.get("declinedBy")))
                .declinedReason(str(addon.get("declinedReason")))
                .declinedAt(str(addon.get("declinedAt")))
                .dispatchedBy(str(addon.get("dispatchedBy")))
                .dispatchedAt(str(addon.get("dispatchedAt")))
                .installedAt(str(addon.get("installedAt")))
                .lastError(str(addon.get("lastError")))
                .dispatchLogs(toStringList(addon.get("dispatchLogs")))
                .updatedAt(str(addon.get("updatedAt")))
                .build();
        return toAddonMap(addonRepository.save(doc));
    }

    @Override
    public Optional<Map<String, Object>> findClusterSecurityAddonByClusterId(String clusterId) {
        if (clusterId == null || clusterId.isBlank()) return Optional.empty();
        return addonRepository.findById(clusterId.trim()).map(this::toAddonMap);
    }

    @Override
    public Optional<Map<String, Object>> findClusterSecurityAddonByWorkspace(String workspaceNamespace) {
        if (workspaceNamespace == null || workspaceNamespace.isBlank()) return Optional.empty();
        List<ClusterSecurityAddonDocument> matches =
                addonRepository.findAllByWorkspaceNamespaceIgnoreCase(workspaceNamespace.trim());
        if (matches == null || matches.isEmpty()) return Optional.empty();

        // Prefer real UUID cluster records over legacy workspace-keyed records
        List<ClusterSecurityAddonDocument> uuidMatches = matches.stream()
                .filter(d -> isUuid(d.getClusterId()))
                .toList();
        List<ClusterSecurityAddonDocument> pool = uuidMatches.isEmpty() ? matches : uuidMatches;

        return pool.stream()
                .max(Comparator
                        .comparingInt((ClusterSecurityAddonDocument d) -> statusRank(d.getStatus()))
                        .thenComparing(d -> str(d.getUpdatedAt())))
                .map(this::toAddonMap);
    }

    private boolean isUuid(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            UUID.fromString(value.trim());
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private int statusRank(String status) {
        if (status == null) return 0;
        return switch (status.trim().toUpperCase(Locale.ROOT)) {
            case "ACTIVE" -> 8;
            case "INSTALLED_HIDDEN" -> 7;
            case "INSTALLING" -> 6;
            case "REQUESTED" -> 5;
            case "UNINSTALLING" -> 4;
            case "FAILED" -> 3;
            case "DECLINED" -> 2;
            default -> 1;
        };
    }

    @Override
    public void deleteClusterSecurityAddon(String clusterId) {
        addonRepository.deleteById(clusterId);
    }

    @Override
    public List<Map<String, Object>> findAllClusterSecurityAddons() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ClusterSecurityAddonDocument doc : addonRepository.findAll()) {
            out.add(toAddonMap(doc));
        }
        return out;
    }

    private Map<String, Object> toAddonMap(ClusterSecurityAddonDocument d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("clusterId", d.getClusterId());
        m.put("clusterName", d.getClusterName());
        m.put("clusterType", d.getClusterType());
        m.put("workspaceNamespace", d.getWorkspaceNamespace());
        m.put("status", d.getStatus());
        m.put("clientVisible", d.isClientVisible());
        m.put("kyvernoEnabled", d.isKyvernoEnabled());
        m.put("falcoEnabled", d.isFalcoEnabled());
        m.put("requestedBy", d.getRequestedBy());
        m.put("requestedByUserId", d.getRequestedByUserId());
        m.put("requestedByEmail", d.getRequestedByEmail());
        m.put("requestedAt", d.getRequestedAt());
        m.put("declinedBy", d.getDeclinedBy());
        m.put("declinedReason", d.getDeclinedReason());
        m.put("declinedAt", d.getDeclinedAt());
        m.put("dispatchedBy", d.getDispatchedBy());
        m.put("dispatchedAt", d.getDispatchedAt());
        m.put("installedAt", d.getInstalledAt());
        m.put("lastError", d.getLastError());
        m.put("dispatchLogs", d.getDispatchLogs() == null ? List.of() : d.getDispatchLogs());
        m.put("updatedAt", d.getUpdatedAt());
        return m;
    }

    private List<String> toStringList(Object o) {
        if (!(o instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null) out.add(String.valueOf(item));
        }
        return out;
    }

    private boolean toBool(Object o) {
        if (o instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(String.valueOf(o));
    }

    private Map<String, Object> toAlertMap(RuntimeSecurityAlertDocument d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.getId());
        m.put("externalUuid", d.getExternalUuid());
        m.put("priority", d.getPriority());
        m.put("rule", d.getRule());
        m.put("output", d.getOutput());
        m.put("namespace", d.getNamespace());
        m.put("podName", d.getPodName());
        m.put("containerName", d.getContainerName());
        m.put("hostname", d.getHostname());
        m.put("source", d.getSource());
        m.put("status", d.getStatus());
        m.put("acknowledgedBy", d.getAcknowledgedBy());
        m.put("acknowledgedAt", d.getAcknowledgedAt());
        m.put("occurredAt", d.getOccurredAt());
        m.put("createdAt", d.getCreatedAt());
        return m;
    }

    private Map<String, Object> toPolicyMap(PolicyComplianceReportDocument d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("namespace", d.getNamespace());
        m.put("clusterName", d.getClusterName());
        m.put("enforcementMode", d.getEnforcementMode());
        m.put("passCount", d.getPassCount());
        m.put("failCount", d.getFailCount());
        m.put("warnCount", d.getWarnCount());
        m.put("errorCount", d.getErrorCount());
        m.put("skipCount", d.getSkipCount());
        m.put("policies", d.getPolicies() == null ? List.of() : d.getPolicies());
        m.put("updatedAt", d.getUpdatedAt());
        return m;
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private int toInt(Object o) {
        if (o instanceof Number n) return n.intValue();
        try {
            return o == null ? 0 : Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}

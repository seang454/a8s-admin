package co.istad.security.service;

import co.istad.security.service.port.input.SecurityPostureUseCase;
import co.istad.security.service.port.output.ImageSignaturePort;
import co.istad.security.service.port.output.SecurityPostureRepositoryPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class SecurityPostureApplicationServiceImpl implements SecurityPostureUseCase {

    private static final Logger log = LoggerFactory.getLogger(SecurityPostureApplicationServiceImpl.class);

    /** So a no is not followed by the same request a minute later. */
    private static final Duration WAIT_AFTER_DECLINE = Duration.ofHours(24);

    private final ImageSignaturePort imageSignaturePort;
    private final SecurityPostureRepositoryPort repositoryPort;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ConcurrentHashMap<String, Instant> alertCooldownMap = new ConcurrentHashMap<>();

    @Value("${a8s.runtime-security.notification-service-url:http://localhost:20272}")
    private String notificationServiceUrl;

    @Value("${a8s.runtime-security.alert-admin-email:}")
    private String alertAdminEmail;

    @Value("${a8s.runtime-security.alert-cooldown-seconds:300}")
    private long alertCooldownSeconds;

    @Override
    public Map<String, Object> getWorkspacePosture(String workspaceNamespace, String projectName, String clusterId) {
        Map<String, Object> signedImages = imageSignaturePort.getWorkspaceSignedImages(workspaceNamespace, projectName);
        // By cluster, like the admin page: a cluster an admin set up without a request belongs to no workspace here.
        Optional<Map<String, Object>> addonOpt = clusterId != null && !clusterId.isBlank()
                ? repositoryPort.findClusterSecurityAddonByClusterId(clusterId.trim())
                : repositoryPort.findClusterSecurityAddonByWorkspace(workspaceNamespace);

        String addonStatus = addonOpt.map(m -> str(m.get("status"))).filter(s -> !s.isBlank()).orElse("NOT_INSTALLED");
        boolean clientVisible = addonOpt.map(m -> Boolean.TRUE.equals(m.get("clientVisible"))).orElse(false);

        Map<String, Object> addonState = new LinkedHashMap<>();
        addonState.put("status", addonStatus);
        addonState.put("clientVisible", clientVisible);
        addonState.put("clusterId", addonOpt.map(m -> str(m.get("clusterId"))).orElse(""));
        addonState.put("clusterName", addonOpt.map(m -> str(m.get("clusterName"))).orElse(""));
        addonState.put("requestedAt", addonOpt.map(m -> str(m.get("requestedAt"))).orElse(""));
        addonState.put("installedAt", addonOpt.map(m -> str(m.get("installedAt"))).orElse(""));
        addonState.put("declinedReason", addonOpt.map(m -> str(m.get("declinedReason"))).orElse(""));
        addonState.put("declinedBy", addonOpt.map(m -> str(m.get("declinedBy"))).orElse(""));
        addonState.put("declinedAt", addonOpt.map(m -> str(m.get("declinedAt"))).orElse(""));
        addonState.put("requestAgainAt", addonOpt.map(SecurityPostureApplicationServiceImpl::requestAgainAt).map(Instant::toString).orElse(""));

        Optional<Map<String, Object>> policyOpt = clientVisible
                ? repositoryPort.findPolicyComplianceByNamespace(workspaceNamespace)
                : Optional.empty();

        Map<String, Object> policyCompliance;
        if (clientVisible && policyOpt.isPresent()) {
            policyCompliance = new LinkedHashMap<>(policyOpt.get());
            policyCompliance.put("configured", true);
            policyCompliance.put("visibleToClient", true);
        } else {
            policyCompliance = new LinkedHashMap<>();
            policyCompliance.put("configured", clientVisible);
            policyCompliance.put("visibleToClient", clientVisible);
            policyCompliance.put("namespace", workspaceNamespace);
            policyCompliance.put("enforcementMode", "Audit");
            policyCompliance.put("passCount", 0);
            policyCompliance.put("failCount", 0);
            policyCompliance.put("warnCount", 0);
            policyCompliance.put("policies", List.of());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("workspaceNamespace", workspaceNamespace);
        result.put("projectName", projectName);
        result.put("addonState", addonState);
        result.put("signedImages", signedImages);
        result.put("policyCompliance", policyCompliance);
        return result;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> ingestRuntimeAlert(Map<String, Object> payload) {
        Map<String, Object> outputFields = payload.get("output_fields") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();

        String externalUuid = str(payload.get("uuid"));
        String priority = normalizePriority(str(payload.get("priority")));
        String rule = whiteLabel(str(payload.get("rule")));
        String output = whiteLabel(str(payload.get("output")));
        String namespace = firstNonBlank(
                str(outputFields.get("k8s.ns.name")),
                str(payload.get("namespace")),
                "cluster"
        );
        String podName = firstNonBlank(
                str(outputFields.get("k8s.pod.name")),
                str(payload.get("podName")),
                ""
        );
        String containerName = firstNonBlank(
                str(outputFields.get("container.name")),
                str(payload.get("containerName")),
                ""
        );
        String hostname = firstNonBlank(
                str(payload.get("hostname")),
                str(outputFields.get("k8s.node.name")),
                ""
        );
        String source = firstNonBlank(str(payload.get("source")), "syscall");
        String occurredAt = firstNonBlank(str(payload.get("time")), Instant.now().toString());

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", UUID.randomUUID().toString());
        record.put("externalUuid", externalUuid);
        record.put("priority", priority);
        record.put("rule", rule.isBlank() ? "Runtime Policy Violation" : rule);
        record.put("output", output);
        record.put("namespace", namespace);
        record.put("podName", podName);
        record.put("containerName", containerName);
        record.put("hostname", hostname);
        record.put("source", source);
        record.put("status", "OPEN");
        record.put("acknowledgedBy", "");
        record.put("acknowledgedAt", "");
        record.put("occurredAt", occurredAt);
        record.put("createdAt", Instant.now().toString());

        Map<String, Object> saved = repositoryPort.saveRuntimeAlert(record);
        if (isCriticalRuntimePriority(priority)) {
            dispatchCriticalRuntimeNotification(saved);
        }
        return saved;
    }

    private boolean isCriticalRuntimePriority(String priority) {
        if (priority == null) return false;
        return "Critical".equalsIgnoreCase(priority)
                || "Error".equalsIgnoreCase(priority)
                || "Emergency".equalsIgnoreCase(priority)
                || "Alert".equalsIgnoreCase(priority);
    }

    private void dispatchCriticalRuntimeNotification(Map<String, Object> alert) {
        String rule = str(alert.get("rule"));
        String namespace = str(alert.get("namespace"));
        String podName = str(alert.get("podName"));
        String priority = str(alert.get("priority"));
        String hostname = str(alert.get("hostname"));
        String output = str(alert.get("output"));

        String dedupeKey = rule + "|" + namespace + "|" + podName;
        Instant now = Instant.now();
        long cooldown = Math.max(alertCooldownSeconds, 30L);
        Instant previous = alertCooldownMap.get(dedupeKey);
        if (previous != null && now.isBefore(previous.plusSeconds(cooldown))) {
            return;
        }
        alertCooldownMap.put(dedupeKey, now);

        String base = notificationServiceUrl != null && !notificationServiceUrl.isBlank()
                ? notificationServiceUrl.replaceAll("/+$", "")
                : "http://localhost:20272";
        String endpoint = base + "/api/v1/notifications";

        Thread.startVirtualThread(() -> {
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("recipientUserUuid", "00000000-0000-4000-8000-000000000000");
                payload.put("recipientEmail", alertAdminEmail != null && !alertAdminEmail.isBlank() ? alertAdminEmail.trim() : null);
                payload.put("recipientPhone", null);
                payload.put("title", "Runtime Security Alert (" + priority + ") — " + rule);
                payload.put("body", String.format(
                        "Namespace: %s | Pod: %s | Node: %s%n%s",
                        namespace.isBlank() ? "cluster" : namespace,
                        podName.isBlank() ? "n/a" : podName,
                        hostname.isBlank() ? "n/a" : hostname,
                        output
                ));
                payload.put("tone", "CRITICAL");
                payload.put("type", "SECURITY_ALERT");
                payload.put("dataJson", objectMapper.writeValueAsString(Map.of(
                        "kind", "RUNTIME_SECURITY_ALERT",
                        "alertId", str(alert.get("id")),
                        "priority", priority,
                        "rule", rule,
                        "namespace", namespace,
                        "podName", podName
                )));

                String json = objectMapper.writeValueAsString(payload);
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(8))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build();
                HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    log.info("Forwarded {} runtime alert '{}' to notification-service.", priority, rule);
                } else {
                    log.debug("Notification-service returned HTTP {} for runtime alert '{}'", resp.statusCode(), rule);
                }
            } catch (Exception ex) {
                log.debug("Could not forward critical runtime alert to notification-service: {}", ex.getMessage());
            }
        });
    }

    @Override
    public Map<String, Object> ingestPolicyCompliance(Map<String, Object> payload) {
        String namespace = firstNonBlank(str(payload.get("namespace")), "default");
        String clusterName = firstNonBlank(str(payload.get("clusterName")), "primary-cluster");
        String mode = firstNonBlank(str(payload.get("enforcementMode")), "Audit");

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("namespace", namespace);
        report.put("clusterName", clusterName);
        report.put("enforcementMode", mode);
        report.put("passCount", toInt(payload.get("passCount")));
        report.put("failCount", toInt(payload.get("failCount")));
        report.put("warnCount", toInt(payload.get("warnCount")));
        report.put("errorCount", toInt(payload.get("errorCount")));
        report.put("skipCount", toInt(payload.get("skipCount")));
        report.put("policies", payload.get("policies") instanceof List<?> list ? list : List.of());
        report.put("updatedAt", Instant.now().toString());

        return repositoryPort.savePolicyCompliance(namespace, report);
    }

    @Override
    public Map<String, Object> listRuntimeAlerts(String priority, String status, String namespace, String query, int limit) {
        List<Map<String, Object>> all = repositoryPort.findAllRuntimeAlerts();
        all.sort((a, b) -> str(b.get("occurredAt")).compareTo(str(a.get("occurredAt"))));

        int openCount = 0;
        int criticalCount = 0;
        int warningCount = 0;
        int acknowledgedCount = 0;

        for (Map<String, Object> item : all) {
            String st = str(item.get("status"));
            String pr = str(item.get("priority"));
            if ("ACKNOWLEDGED".equalsIgnoreCase(st)) {
                acknowledgedCount++;
            } else {
                openCount++;
                if ("Critical".equalsIgnoreCase(pr) || "Error".equalsIgnoreCase(pr) || "Emergency".equalsIgnoreCase(pr) || "Alert".equalsIgnoreCase(pr)) {
                    criticalCount++;
                } else if ("Warning".equalsIgnoreCase(pr)) {
                    warningCount++;
                }
            }
        }

        String pFilter = priority == null ? "" : priority.trim().toLowerCase(Locale.ROOT);
        String sFilter = status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
        String nFilter = namespace == null ? "" : namespace.trim().toLowerCase(Locale.ROOT);
        String qFilter = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> filtered = new ArrayList<>();
        int safeLimit = Math.min(Math.max(limit, 1), 200);
        for (Map<String, Object> item : all) {
            if (!pFilter.isEmpty() && !str(item.get("priority")).toLowerCase(Locale.ROOT).equals(pFilter)) continue;
            if (!sFilter.isEmpty() && !str(item.get("status")).toLowerCase(Locale.ROOT).equals(sFilter)) continue;
            if (!nFilter.isEmpty() && !str(item.get("namespace")).toLowerCase(Locale.ROOT).contains(nFilter)) continue;
            if (!qFilter.isEmpty()) {
                String haystack = (str(item.get("rule")) + " " + str(item.get("output")) + " " + str(item.get("podName")) + " " + str(item.get("namespace"))).toLowerCase(Locale.ROOT);
                if (!haystack.contains(qFilter)) continue;
            }
            filtered.add(item);
            if (filtered.size() >= safeLimit) break;
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", all.size());
        summary.put("open", openCount);
        summary.put("critical", criticalCount);
        summary.put("warning", warningCount);
        summary.put("acknowledged", acknowledgedCount);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("summary", summary);
        res.put("alerts", filtered);
        return res;
    }

    @Override
    public Map<String, Object> acknowledgeRuntimeAlert(String alertId, String actor) {
        Map<String, Object> existing = repositoryPort.findRuntimeAlertById(alertId)
                .orElseThrow(() -> new NoSuchElementException("Runtime alert not found: " + alertId));
        Map<String, Object> updated = new LinkedHashMap<>(existing);
        updated.put("status", "ACKNOWLEDGED");
        updated.put("acknowledgedBy", actor == null ? "admin" : actor);
        updated.put("acknowledgedAt", Instant.now().toString());
        return repositoryPort.saveRuntimeAlert(updated);
    }

    @Override
    public Map<String, Object> getClusterPolicyCompliance() {
        List<Map<String, Object>> reports = repositoryPort.findAllPolicyComplianceReports();
        int totalPass = 0;
        int totalFail = 0;
        int totalWarn = 0;
        for (Map<String, Object> r : reports) {
            totalPass += toInt(r.get("passCount"));
            totalFail += toInt(r.get("failCount"));
            totalWarn += toInt(r.get("warnCount"));
        }
        int totalChecks = totalPass + totalFail + totalWarn;
        int passRate = totalChecks > 0 ? Math.round((totalPass * 100f) / totalChecks) : 100;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("namespacesMonitored", reports.size());
        summary.put("passCount", totalPass);
        summary.put("failCount", totalFail);
        summary.put("warnCount", totalWarn);
        summary.put("passRate", passRate);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("summary", summary);
        res.put("reports", reports);
        return res;
    }

    @Override
    public Map<String, Object> requestClusterSecurityAddon(
            String workspaceNamespace,
            String clusterId,
            String clusterName,
            String clusterType,
            String actor,
            String requesterUserId,
            String requesterEmail
    ) {
        String key = firstNonBlank(clusterId, workspaceNamespace, "default-cluster");
        Map<String, Object> existing = (clusterId != null && !clusterId.isBlank())
                ? repositoryPort.findClusterSecurityAddonByClusterId(clusterId.trim()).orElse(null)
                : repositoryPort.findClusterSecurityAddonByWorkspace(workspaceNamespace).orElse(null);

        String now = Instant.now().toString();
        Map<String, Object> record = existing != null ? new LinkedHashMap<>(existing) : new LinkedHashMap<>();
        record.put("clusterId", firstNonBlank(clusterId, str(record.get("clusterId")), key));
        record.put("clusterName", firstNonBlank(clusterName, str(record.get("clusterName")), workspaceNamespace));
        record.put("clusterType", firstNonBlank(clusterType, str(record.get("clusterType")), "IMPORTED"));
        record.put("workspaceNamespace", firstNonBlank(workspaceNamespace, str(record.get("workspaceNamespace")), ""));

        switch (str(record.get("status")).toUpperCase(Locale.ROOT)) {
            case "", "NOT_INSTALLED", "FAILED" -> { }
            case "DECLINED" -> {
                if (requestAgainAt(record) != null) {
                    throw new IllegalStateException("This request was declined. You can ask again 24 hours after that.");
                }
            }
            case "REQUESTED" -> throw new IllegalStateException("Security is already requested for this cluster. An admin will look at it.");
            case "UNINSTALLING" -> throw new IllegalStateException("Security is being removed from this cluster. Try again when that is done.");
            default -> throw new IllegalStateException("Security is already set up for this cluster.");
        }
        record.put("status", "REQUESTED");
        record.put("clientVisible", false);
        record.put("lastError", "");
        record.put("declinedReason", "");
        record.put("declinedBy", "");
        record.put("declinedAt", "");
        record.put("requestedBy", firstNonBlank(actor, "user"));
        record.put("requestedByUserId", firstNonBlank(requesterUserId, str(record.get("requestedByUserId")), ""));
        record.put("requestedByEmail", firstNonBlank(requesterEmail, str(record.get("requestedByEmail")), ""));
        record.put("requestedAt", now);
        record.put("updatedAt", now);
        return repositoryPort.saveClusterSecurityAddon(record);
    }

    /** When a declined request may be repeated; null when it may be now. */
    private static Instant requestAgainAt(Map<String, Object> record) {
        Object declinedAt = record.get("declinedAt");
        if (!"DECLINED".equalsIgnoreCase(String.valueOf(record.get("status"))) || declinedAt == null) return null;
        try {
            Instant again = Instant.parse(declinedAt.toString()).plus(WAIT_AFTER_DECLINE);
            return again.isAfter(Instant.now()) ? again : null;
        } catch (java.time.format.DateTimeParseException ex) {
            return null;
        }
    }

    @Override
    public Map<String, Object> declineClusterSecurityRequest(String clusterId, String reason, String actor) {
        Map<String, Object> existing = repositoryPort.findClusterSecurityAddonByClusterId(clusterId)
                .orElseThrow(() -> new NoSuchElementException("Cluster security add-on record not found: " + clusterId));
        String cleanedReason = reason == null ? "" : reason.trim();
        if (cleanedReason.isBlank()) {
            throw new IllegalArgumentException("Decline reason is required.");
        }
        String now = Instant.now().toString();
        Map<String, Object> record = new LinkedHashMap<>(existing);
        record.put("status", "DECLINED");
        record.put("clientVisible", false);
        record.put("declinedReason", cleanedReason);
        record.put("declinedBy", firstNonBlank(actor, "admin"));
        record.put("declinedAt", now);
        record.put("updatedAt", now);
        return repositoryPort.saveClusterSecurityAddon(record);
    }

    @Override
    public Map<String, Object> listClusterSecurityAddons(String statusFilter, String query) {
        List<Map<String, Object>> all = repositoryPort.findAllClusterSecurityAddons();
        all.sort((a, b) -> str(b.get("updatedAt")).compareTo(str(a.get("updatedAt"))));

        int requested = 0;
        int dispatched = 0;
        int active = 0;
        int notInstalled = 0;
        int failed = 0;

        for (Map<String, Object> item : all) {
            String st = str(item.get("status")).toUpperCase(Locale.ROOT);
            switch (st) {
                case "REQUESTED" -> requested++;
                case "INSTALLING", "INSTALLED_HIDDEN" -> dispatched++;
                case "ACTIVE" -> {
                    dispatched++;
                    active++;
                }
                case "FAILED" -> failed++;
                default -> notInstalled++;
            }
        }

        String sFilter = statusFilter == null ? "" : statusFilter.trim().toUpperCase(Locale.ROOT);
        String qFilter = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> item : all) {
            String st = str(item.get("status")).toUpperCase(Locale.ROOT);
            if (!sFilter.isEmpty()) {
                if ("DISPATCHED".equals(sFilter)) {
                    if (!"INSTALLING".equals(st) && !"INSTALLED_HIDDEN".equals(st) && !"ACTIVE".equals(st)) continue;
                } else if (!st.equals(sFilter)) {
                    continue;
                }
            }
            if (!qFilter.isEmpty()) {
                String hay = (str(item.get("clusterName")) + " " + str(item.get("clusterId")) + " " + str(item.get("workspaceNamespace")) + " " + str(item.get("requestedBy"))).toLowerCase(Locale.ROOT);
                if (!hay.contains(qFilter)) continue;
            }
            filtered.add(item);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", all.size());
        summary.put("requested", requested);
        summary.put("dispatched", dispatched);
        summary.put("active", active);
        summary.put("notInstalled", notInstalled);
        summary.put("failed", failed);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("summary", summary);
        res.put("addons", filtered);
        return res;
    }

    @Override
    public Map<String, Object> dispatchClusterSecurityInstall(
            String clusterId,
            String clusterName,
            String clusterType,
            String workspaceNamespace,
            boolean includeFalco,
            String actor
    ) {
        String key = firstNonBlank(clusterId, workspaceNamespace);
        Map<String, Object> existing = repositoryPort.findClusterSecurityAddonByClusterId(key).orElse(null);
        String now = Instant.now().toString();

        Map<String, Object> record = existing != null ? new LinkedHashMap<>(existing) : new LinkedHashMap<>();
        record.put("clusterId", key);
        record.put("clusterName", firstNonBlank(clusterName, str(record.get("clusterName")), key));
        record.put("clusterType", firstNonBlank(clusterType, str(record.get("clusterType")), "IMPORTED"));
        record.put("workspaceNamespace", firstNonBlank(workspaceNamespace, str(record.get("workspaceNamespace")), ""));
        record.put("status", "INSTALLING");
        record.put("clientVisible", false); // Dark launch: strictly hidden until Admin explicitly toggles ON
        record.put("kyvernoEnabled", true);
        record.put("falcoEnabled", includeFalco);
        record.put("dispatchedBy", firstNonBlank(actor, "admin"));
        record.put("dispatchedAt", now);
        record.put("lastError", "");
        record.put("updatedAt", now);
        return repositoryPort.saveClusterSecurityAddon(record);
    }

    @Override
    public Map<String, Object> reportAgentInstallResult(String clusterId, boolean success, String errorMessage, List<String> logs) {
        Map<String, Object> existing = repositoryPort.findClusterSecurityAddonByClusterId(clusterId)
                .orElseThrow(() -> new NoSuchElementException("Cluster security add-on record not found: " + clusterId));
        String now = Instant.now().toString();
        Map<String, Object> record = new LinkedHashMap<>(existing);
        if (success) {
            boolean alreadyVisible = Boolean.TRUE.equals(record.get("clientVisible"));
            record.put("status", alreadyVisible ? "ACTIVE" : "INSTALLED_HIDDEN");
            record.put("installedAt", now);
            record.put("lastError", "");
        } else {
            record.put("status", "FAILED");
            record.put("clientVisible", false);
            record.put("lastError", firstNonBlank(whiteLabel(errorMessage), "Agent installation failed on target cluster."));
        }
        if (logs != null && !logs.isEmpty()) {
            record.put("dispatchLogs", logs);
        }
        record.put("updatedAt", now);
        return repositoryPort.saveClusterSecurityAddon(record);
    }

    @Override
    public Map<String, Object> toggleClusterSecurityClientAccess(String clusterId, boolean enabled, String actor) {
        Map<String, Object> existing = repositoryPort.findClusterSecurityAddonByClusterId(clusterId)
                .orElseThrow(() -> new NoSuchElementException("Cluster security add-on record not found: " + clusterId));
        String currentStatus = str(existing.get("status")).toUpperCase(Locale.ROOT);
        if (enabled && !"INSTALLED_HIDDEN".equals(currentStatus) && !"ACTIVE".equals(currentStatus)) {
            throw new IllegalStateException("Cannot enable client visibility before installation completes (current status: " + currentStatus + ").");
        }
        Map<String, Object> record = new LinkedHashMap<>(existing);
        record.put("clientVisible", enabled);
        if (enabled) {
            record.put("status", "ACTIVE");
        } else if ("ACTIVE".equals(currentStatus)) {
            record.put("status", "INSTALLED_HIDDEN");
        }
        record.put("updatedAt", Instant.now().toString());
        return repositoryPort.saveClusterSecurityAddon(record);
    }

    @Override
    public void deleteClusterSecurityRecord(String clusterId, boolean clusterGone) {
        Map<String, Object> existing = repositoryPort.findClusterSecurityAddonByClusterId(clusterId)
                .orElseThrow(() -> new NoSuchElementException("Cluster security add-on record not found: " + clusterId));
        String status = str(existing.get("status")).toUpperCase(Locale.ROOT);
        // Otherwise the tools would stay on the cluster without anyone knowing
        if (!clusterGone && java.util.Set.of("INSTALLING", "UNINSTALLING", "INSTALLED_HIDDEN", "ACTIVE").contains(status)) {
            throw new IllegalStateException("The security tools may still be on this cluster. Uninstall them first.");
        }
        repositoryPort.deleteClusterSecurityAddon(clusterId);
    }

    @Override
    public Map<String, Object> dispatchClusterSecurityUninstall(String clusterId, String actor) {
        Map<String, Object> existing = repositoryPort.findClusterSecurityAddonByClusterId(clusterId)
                .orElseThrow(() -> new NoSuchElementException("Cluster security add-on record not found: " + clusterId));
        Map<String, Object> record = new LinkedHashMap<>(existing);
        record.put("status", "UNINSTALLING");
        record.put("clientVisible", false); // Revoke client visibility immediately
        record.put("lastError", "");
        record.put("updatedAt", Instant.now().toString());
        return repositoryPort.saveClusterSecurityAddon(record);
    }

    @Override
    public Map<String, Object> reportAgentUninstallResult(String clusterId, boolean success, String errorMessage, List<String> logs) {
        Map<String, Object> existing = repositoryPort.findClusterSecurityAddonByClusterId(clusterId)
                .orElseThrow(() -> new NoSuchElementException("Cluster security add-on record not found: " + clusterId));
        Map<String, Object> record = new LinkedHashMap<>(existing);
        if (success) {
            record.put("status", "NOT_INSTALLED");
            record.put("clientVisible", false);
            record.put("kyvernoEnabled", false);
            record.put("falcoEnabled", false);
            record.put("installedAt", "");
            record.put("dispatchedAt", "");
            record.put("dispatchedBy", "");
            record.put("lastError", "");
        } else {
            record.put("status", "FAILED");
            record.put("clientVisible", false);
            record.put("lastError", firstNonBlank(whiteLabel(errorMessage), "Agent uninstallation failed on target cluster."));
        }
        if (logs != null && !logs.isEmpty()) {
            record.put("dispatchLogs", logs);
        }
        record.put("updatedAt", Instant.now().toString());
        return repositoryPort.saveClusterSecurityAddon(record);
    }

    private String normalizePriority(String raw) {
        if (raw == null || raw.isBlank()) return "Warning";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("emerg") || lower.contains("alert") || lower.contains("crit")) return "Critical";
        if (lower.contains("err")) return "Error";
        if (lower.contains("warn")) return "Warning";
        if (lower.contains("notice")) return "Notice";
        return "Info";
    }

    private String whiteLabel(String text) {
        if (text == null || text.isBlank()) return "";
        return text
                .replaceAll("(?i)falcosidekick", "Runtime Guard")
                .replaceAll("(?i)falco", "Runtime Guard")
                .replaceAll("(?i)kyverno", "Policy Engine");
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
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

package co.istad.cluster.application.agent;

import co.istad.cluster.service.port.output.AgentProxyPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class ClusterHealthAgentService {

    private static final Pattern QUANTITY_PATTERN = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)([a-zA-Z]*)$");

    private final AgentSessionRegistry agentSessionRegistry;
    private final ObjectMapper objectMapper;

    public record NodeHealthMetric(
            String nodeName,
            boolean ready,
            List<String> roles,
            String kubeletVersion,
            double cpuUsageCores,
            double cpuCapacityCores,
            long memoryUsageBytes,
            long memoryCapacityBytes
    ) {}

    public record ClusterHealthResponse(
            boolean connected,
            String errorMessage,
            int totalPods,
            int runningPods,
            int failedPods,
            int totalDeployments,
            int readyDeployments,
            boolean metricsServerAvailable,
            /* Present, whether it works or not: the two need different repairs. */
            boolean metricsServerInstalled,
            List<NodeHealthMetric> nodes
    ) {}

    public ClusterHealthResponse fetchClusterHealth(UUID clusterId) {
        if (!agentSessionRegistry.isConnected(clusterId)) {
            return new ClusterHealthResponse(
                    false,
                    "a8s-agent is not connected for this cluster. Ensure the agent pod is running inside the cluster.",
                    0, 0, 0, 0, 0, false, false, List.of()
            );
        }

        CompletableFuture<AgentProxyPort.K8sApiResponse> nodesFuture = CompletableFuture.supplyAsync(
                () -> agentSessionRegistry.sendApiRequest(clusterId, "GET", "/api/v1/nodes", null, "application/json")
        );
        CompletableFuture<AgentProxyPort.K8sApiResponse> metricsFuture = CompletableFuture.supplyAsync(
                () -> agentSessionRegistry.sendApiRequest(clusterId, "GET", "/apis/metrics.k8s.io/v1beta1/nodes", null, "application/json")
        );
        CompletableFuture<AgentProxyPort.K8sApiResponse> podsFuture = CompletableFuture.supplyAsync(
                () -> agentSessionRegistry.sendApiRequest(clusterId, "GET", "/api/v1/pods", null, "application/json")
        );
        CompletableFuture<AgentProxyPort.K8sApiResponse> deploymentsFuture = CompletableFuture.supplyAsync(
                () -> agentSessionRegistry.sendApiRequest(clusterId, "GET", "/apis/apps/v1/deployments", null, "application/json")
        );

        AgentProxyPort.K8sApiResponse nodesResp = nodesFuture.join();
        AgentProxyPort.K8sApiResponse metricsResp = metricsFuture.join();
        AgentProxyPort.K8sApiResponse podsResp = podsFuture.join();
        AgentProxyPort.K8sApiResponse deploymentsResp = deploymentsFuture.join();

        List<String> warnings = new ArrayList<>();

        // 1. Parse live metrics-server usage (optional)
        boolean metricsServerAvailable = false;
        Map<String, Double> cpuUsageByNode = new HashMap<>();
        Map<String, Long> memUsageByNode = new HashMap<>();
        if (metricsResp.statusCode() >= 200 && metricsResp.statusCode() < 300) {
            try {
                JsonNode root = objectMapper.readTree(metricsResp.body());
                JsonNode items = root.path("items");
                if (items.isArray()) {
                    metricsServerAvailable = true;
                    for (JsonNode item : items) {
                        String nodeName = item.path("metadata").path("name").asText("");
                        if (!nodeName.isBlank()) {
                            cpuUsageByNode.put(nodeName, parseCpuCores(item.path("usage").path("cpu").asText("0")));
                            memUsageByNode.put(nodeName, parseMemoryBytes(item.path("usage").path("memory").asText("0")));
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("Could not parse node metrics for cluster {}: {}", clusterId, ex.getMessage());
            }
        }

        // 2. Parse nodes
        List<NodeHealthMetric> nodes = new ArrayList<>();
        if (nodesResp.statusCode() >= 200 && nodesResp.statusCode() < 300) {
            try {
                JsonNode root = objectMapper.readTree(nodesResp.body());
                JsonNode items = root.path("items");
                if (items.isArray()) {
                    for (JsonNode item : items) {
                        JsonNode metadata = item.path("metadata");
                        JsonNode status = item.path("status");
                        String nodeName = metadata.path("name").asText("unknown");

                        boolean ready = false;
                        JsonNode conditions = status.path("conditions");
                        if (conditions.isArray()) {
                            for (JsonNode cond : conditions) {
                                if ("Ready".equalsIgnoreCase(cond.path("type").asText())) {
                                    ready = "True".equalsIgnoreCase(cond.path("status").asText());
                                    break;
                                }
                            }
                        }

                        List<String> roles = new ArrayList<>();
                        JsonNode labels = metadata.path("labels");
                        if (labels.isObject()) {
                            Iterator<String> fieldNames = labels.fieldNames();
                            while (fieldNames.hasNext()) {
                                String key = fieldNames.next();
                                if (key.startsWith("node-role.kubernetes.io/")) {
                                    String role = key.substring("node-role.kubernetes.io/".length());
                                    if (!role.isBlank()) {
                                        roles.add(role);
                                    }
                                }
                            }
                        }
                        if (roles.isEmpty()) {
                            roles.add("worker");
                        }

                        String kubeletVersion = status.path("nodeInfo").path("kubeletVersion").asText("");
                        JsonNode allocatable = status.path("allocatable");
                        JsonNode capacity = status.path("capacity");
                        String cpuStr = !allocatable.path("cpu").asText("").isBlank()
                                ? allocatable.path("cpu").asText("")
                                : capacity.path("cpu").asText("0");
                        String memStr = !allocatable.path("memory").asText("").isBlank()
                                ? allocatable.path("memory").asText("")
                                : capacity.path("memory").asText("0");

                        double cpuCap = parseCpuCores(cpuStr);
                        long memCap = parseMemoryBytes(memStr);

                        nodes.add(new NodeHealthMetric(
                                nodeName,
                                ready,
                                roles,
                                kubeletVersion,
                                cpuUsageByNode.getOrDefault(nodeName, 0.0),
                                cpuCap,
                                memUsageByNode.getOrDefault(nodeName, 0L),
                                memCap
                        ));
                    }
                }
            } catch (Exception ex) {
                warnings.add("Failed to parse /api/v1/nodes: " + ex.getMessage());
            }
        } else {
            warnings.add("Nodes API returned HTTP " + nodesResp.statusCode());
        }

        // 3. Parse pods
        int totalPods = 0;
        int runningPods = 0;
        int failedPods = 0;
        if (podsResp.statusCode() >= 200 && podsResp.statusCode() < 300) {
            try {
                JsonNode items = objectMapper.readTree(podsResp.body()).path("items");
                if (items.isArray()) {
                    totalPods = items.size();
                    for (JsonNode pod : items) {
                        String phase = pod.path("status").path("phase").asText("");
                        if ("Running".equalsIgnoreCase(phase)) {
                            runningPods++;
                        } else if ("Failed".equalsIgnoreCase(phase)) {
                            failedPods++;
                        }
                    }
                }
            } catch (Exception ex) {
                warnings.add("Failed to parse /api/v1/pods: " + ex.getMessage());
            }
        } else {
            warnings.add("Pods API returned HTTP " + podsResp.statusCode());
        }

        // 4. Parse deployments
        int totalDeployments = 0;
        int readyDeployments = 0;
        boolean metricsServerInstalled = metricsServerAvailable;
        if (deploymentsResp.statusCode() >= 200 && deploymentsResp.statusCode() < 300) {
            try {
                JsonNode items = objectMapper.readTree(deploymentsResp.body()).path("items");
                if (items.isArray()) {
                    totalDeployments = items.size();
                    for (JsonNode dep : items) {
                        int desired = dep.path("spec").path("replicas").asInt(1);
                        int ready = dep.path("status").path("readyReplicas").asInt(0);
                        if (desired == 0 || ready >= desired) {
                            readyDeployments++;
                        }
                        if ("metrics-server".equals(dep.path("metadata").path("name").asText())) {
                            metricsServerInstalled = true;
                        }
                    }
                }
            } catch (Exception ex) {
                warnings.add("Failed to parse /apis/apps/v1/deployments: " + ex.getMessage());
            }
        } else {
            warnings.add("Deployments API returned HTTP " + deploymentsResp.statusCode());
        }

        String errorMessage = warnings.isEmpty() ? null : String.join(" | ", warnings);
        return new ClusterHealthResponse(
                true,
                errorMessage,
                totalPods,
                runningPods,
                failedPods,
                totalDeployments,
                readyDeployments,
                metricsServerAvailable,
                metricsServerInstalled,
                nodes
        );
    }

    static double parseCpuCores(String raw) {
        if (raw == null || raw.isBlank()) return 0.0;
        Matcher m = QUANTITY_PATTERN.matcher(raw.trim());
        if (!m.matches()) return 0.0;
        double value = Double.parseDouble(m.group(1));
        return switch (m.group(2)) {
            case "n" -> value / 1_000_000_000.0;
            case "u" -> value / 1_000_000.0;
            case "m" -> value / 1_000.0;
            case "" -> value;
            case "k", "K" -> value * 1_000.0;
            default -> value;
        };
    }

    static long parseMemoryBytes(String raw) {
        if (raw == null || raw.isBlank()) return 0L;
        Matcher m = QUANTITY_PATTERN.matcher(raw.trim());
        if (!m.matches()) return 0L;
        double value = Double.parseDouble(m.group(1));
        return switch (m.group(2)) {
            case "Ki" -> Math.round(value * 1024L);
            case "Mi" -> Math.round(value * 1024L * 1024L);
            case "Gi" -> Math.round(value * 1024L * 1024L * 1024L);
            case "Ti" -> Math.round(value * 1024L * 1024L * 1024L * 1024L);
            case "k", "K" -> Math.round(value * 1_000L);
            case "M" -> Math.round(value * 1_000_000L);
            case "G" -> Math.round(value * 1_000_000_000L);
            case "T" -> Math.round(value * 1_000_000_000_000L);
            case "m" -> Math.round(value / 1_000.0);
            default -> Math.round(value);
        };
    }

    // -------------------------------------------------------------------------
    // Full Kubernetes Dashboard APIs (Overview, Resources, Pod Logs, Pod Delete)
    // -------------------------------------------------------------------------

    public record WorkloadStatusCount(
            String kind,
            int total,
            int healthy,
            int pending,
            int failed
    ) {}

    public record K8sDashboardOverview(
            boolean connected,
            boolean metricsServerAvailable,
            double totalCpuUsageCores,
            double totalCpuCapacityCores,
            long totalMemoryUsageBytes,
            long totalMemoryCapacityBytes,
            List<String> namespaces,
            List<WorkloadStatusCount> workloadStatuses,
            String errorMessage
    ) {}

    public record K8sResourceListResponse(
            boolean connected,
            String kind,
            List<Map<String, Object>> items,
            String errorMessage
    ) {}

    public record K8sPodLogsResponse(
            boolean connected,
            String namespace,
            String podName,
            String container,
            List<String> containers,
            String logs,
            String errorMessage
    ) {}

    public record K8sActionResponse(
            boolean success,
            String message
    ) {}

    private static final Map<String, String> RESOURCE_API_PATHS = Map.ofEntries(
            Map.entry("clusterroles", "/apis/rbac.authorization.k8s.io/v1/clusterroles"),
            Map.entry("namespaces", "/api/v1/namespaces"),
            Map.entry("nodes", "/api/v1/nodes"),
            Map.entry("persistentvolumes", "/api/v1/persistentvolumes"),
            Map.entry("serviceaccounts", "/api/v1/serviceaccounts"),
            Map.entry("storageclasses", "/apis/storage.k8s.io/v1/storageclasses"),
            Map.entry("cronjobs", "/apis/batch/v1/cronjobs"),
            Map.entry("daemonsets", "/apis/apps/v1/daemonsets"),
            Map.entry("deployments", "/apis/apps/v1/deployments"),
            Map.entry("jobs", "/apis/batch/v1/jobs"),
            Map.entry("pods", "/api/v1/pods"),
            Map.entry("replicasets", "/apis/apps/v1/replicasets"),
            Map.entry("replicationcontrollers", "/api/v1/replicationcontrollers"),
            Map.entry("statefulsets", "/apis/apps/v1/statefulsets"),
            Map.entry("ingresses", "/apis/networking.k8s.io/v1/ingresses"),
            Map.entry("ingressclasses", "/apis/networking.k8s.io/v1/ingressclasses"),
            Map.entry("services", "/api/v1/services"),
            Map.entry("configmaps", "/api/v1/configmaps"),
            Map.entry("persistentvolumeclaims", "/api/v1/persistentvolumeclaims"),
            Map.entry("secrets", "/api/v1/secrets"),
            Map.entry("clusterrolebindings", "/apis/rbac.authorization.k8s.io/v1/clusterrolebindings"),
            Map.entry("networkpolicies", "/apis/networking.k8s.io/v1/networkpolicies"),
            Map.entry("rolebindings", "/apis/rbac.authorization.k8s.io/v1/rolebindings"),
            Map.entry("roles", "/apis/rbac.authorization.k8s.io/v1/roles"),
            Map.entry("crds", "/apis/apiextensions.k8s.io/v1/customresourcedefinitions"),
            Map.entry("events", "/api/v1/events")
    );

    private static final java.util.Set<String> CLUSTER_SCOPED_KINDS = java.util.Set.of(
            "clusterrolebindings", "clusterroles", "crds", "ingressclasses",
            "namespaces", "nodes", "persistentvolumes", "storageclasses"
    );

    public K8sDashboardOverview fetchDashboardOverview(UUID clusterId, String namespace) {
        if (!agentSessionRegistry.isConnected(clusterId)) {
            return new K8sDashboardOverview(
                    false, false, 0, 0, 0, 0,
                    List.of(), List.of(), "a8s-agent is not connected."
            );
        }

        boolean hasNs = namespace != null && !namespace.isBlank() && !"ALL".equalsIgnoreCase(namespace);
        String nsPrefix = hasNs ? "/namespaces/" + namespace : "";

        AgentProxyPort.K8sApiResponse nsResp = safeProxyGet(clusterId, "/api/v1/namespaces");
        AgentProxyPort.K8sApiResponse nodesResp = safeProxyGet(clusterId, "/api/v1/nodes");
        AgentProxyPort.K8sApiResponse nodeMetricsResp = safeProxyGet(clusterId, "/apis/metrics.k8s.io/v1beta1/nodes");
        AgentProxyPort.K8sApiResponse podMetricsResp = safeProxyGet(
                clusterId, hasNs ? "/apis/metrics.k8s.io/v1beta1/namespaces/" + namespace + "/pods" : "/apis/metrics.k8s.io/v1beta1/pods"
        );
        AgentProxyPort.K8sApiResponse podsResp = safeProxyGet(clusterId, "/api/v1" + nsPrefix + "/pods");
        AgentProxyPort.K8sApiResponse depsResp = safeProxyGet(clusterId, "/apis/apps/v1" + nsPrefix + "/deployments");
        AgentProxyPort.K8sApiResponse rsResp = safeProxyGet(clusterId, "/apis/apps/v1" + nsPrefix + "/replicasets");
        AgentProxyPort.K8sApiResponse jobsResp = safeProxyGet(clusterId, "/apis/batch/v1" + nsPrefix + "/jobs");
        AgentProxyPort.K8sApiResponse cronJobsResp = safeProxyGet(clusterId, "/apis/batch/v1" + nsPrefix + "/cronjobs");

        List<String> namespaces = new ArrayList<>();
        if (is2xx(nsResp)) {
            for (JsonNode item : readItems(nsResp.body())) {
                String n = item.path("metadata").path("name").asText("");
                if (!n.isBlank()) namespaces.add(n);
            }
            java.util.Collections.sort(namespaces);
        }

        double totalCpuCap = 0;
        long totalMemCap = 0;
        if (is2xx(nodesResp)) {
            for (JsonNode item : readItems(nodesResp.body())) {
                JsonNode alloc = item.path("status").path("allocatable");
                JsonNode cap = item.path("status").path("capacity");
                String cpuStr = !alloc.path("cpu").asText("").isBlank() ? alloc.path("cpu").asText("") : cap.path("cpu").asText("0");
                String memStr = !alloc.path("memory").asText("").isBlank() ? alloc.path("memory").asText("") : cap.path("memory").asText("0");
                totalCpuCap += parseCpuCores(cpuStr);
                totalMemCap += parseMemoryBytes(memStr);
            }
        }

        boolean metricsServerAvailable = is2xx(nodeMetricsResp) || is2xx(podMetricsResp);
        double totalCpuUsage = 0;
        long totalMemUsage = 0;
        if (!hasNs && is2xx(nodeMetricsResp)) {
            for (JsonNode item : readItems(nodeMetricsResp.body())) {
                totalCpuUsage += parseCpuCores(item.path("usage").path("cpu").asText("0"));
                totalMemUsage += parseMemoryBytes(item.path("usage").path("memory").asText("0"));
            }
        } else if (is2xx(podMetricsResp)) {
            for (JsonNode podMetric : readItems(podMetricsResp.body())) {
                for (JsonNode c : podMetric.path("containers")) {
                    totalCpuUsage += parseCpuCores(c.path("usage").path("cpu").asText("0"));
                    totalMemUsage += parseMemoryBytes(c.path("usage").path("memory").asText("0"));
                }
            }
        }

        List<WorkloadStatusCount> statuses = new ArrayList<>();
        statuses.add(computeCronJobStatus(cronJobsResp));
        statuses.add(computeDeploymentStatus(depsResp));
        statuses.add(computeJobStatus(jobsResp));
        statuses.add(computePodStatus(podsResp));
        statuses.add(computeReplicaSetStatus(rsResp));

        return new K8sDashboardOverview(
                true,
                metricsServerAvailable,
                totalCpuUsage,
                totalCpuCap,
                totalMemUsage,
                totalMemCap,
                namespaces,
                statuses,
                null
        );
    }

    public K8sResourceListResponse fetchResources(UUID clusterId, String kind, String namespace) {
        if (!agentSessionRegistry.isConnected(clusterId)) {
            return new K8sResourceListResponse(false, kind, List.of(), "a8s-agent is not connected.");
        }
        String normalizedKind = kind == null ? "pods" : kind.toLowerCase(java.util.Locale.ROOT).trim();
        String basePath = RESOURCE_API_PATHS.get(normalizedKind);
        if (basePath == null) {
            return new K8sResourceListResponse(true, normalizedKind, List.of(), "Unsupported resource kind: " + kind);
        }

        boolean hasNs = namespace != null && !namespace.isBlank() && !"ALL".equalsIgnoreCase(namespace);
        String requestPath = basePath;
        if (hasNs && !CLUSTER_SCOPED_KINDS.contains(normalizedKind)) {
            int lastSlash = basePath.lastIndexOf('/');
            requestPath = basePath.substring(0, lastSlash) + "/namespaces/" + namespace + basePath.substring(lastSlash);
        }

        AgentProxyPort.K8sApiResponse resp = safeProxyGet(clusterId, requestPath);
        if (!is2xx(resp)) {
            return new K8sResourceListResponse(
                    true, normalizedKind, List.of(),
                    "Kubernetes API returned HTTP " + resp.statusCode() + " for " + requestPath
            );
        }

        Map<String, double[]> podMetricsMap = Map.of();
        if ("pods".equals(normalizedKind)) {
            String metricsPath = hasNs
                    ? "/apis/metrics.k8s.io/v1beta1/namespaces/" + namespace + "/pods"
                    : "/apis/metrics.k8s.io/v1beta1/pods";
            AgentProxyPort.K8sApiResponse pmResp = safeProxyGet(clusterId, metricsPath);
            if (is2xx(pmResp)) {
                Map<String, double[]> map = new java.util.HashMap<>();
                for (JsonNode pm : readItems(pmResp.body())) {
                    String ns = pm.path("metadata").path("namespace").asText("");
                    String name = pm.path("metadata").path("name").asText("");
                    double cpu = 0;
                    double mem = 0;
                    for (JsonNode c : pm.path("containers")) {
                        cpu += parseCpuCores(c.path("usage").path("cpu").asText("0"));
                        mem += parseMemoryBytes(c.path("usage").path("memory").asText("0"));
                    }
                    map.put(ns + "/" + name, new double[]{cpu, mem});
                }
                podMetricsMap = map;
            }
        }

        List<Map<String, Object>> normalized = new ArrayList<>();
        for (JsonNode item : readItems(resp.body())) {
            normalized.add(normalizeResourceItem(normalizedKind, item, podMetricsMap));
        }
        return new K8sResourceListResponse(true, normalizedKind, normalized, null);
    }

    public K8sPodLogsResponse fetchPodLogs(UUID clusterId, String namespace, String podName, String container, int tailLines) {
        if (!agentSessionRegistry.isConnected(clusterId)) {
            return new K8sPodLogsResponse(false, namespace, podName, container, List.of(), "", "a8s-agent is not connected.");
        }
        List<String> containers = new ArrayList<>();
        AgentProxyPort.K8sApiResponse podResp = safeProxyGet(
                clusterId, "/api/v1/namespaces/" + namespace + "/pods/" + podName
        );
        if (is2xx(podResp)) {
            try {
                JsonNode spec = objectMapper.readTree(podResp.body()).path("spec");
                for (JsonNode c : spec.path("containers")) {
                    String cName = c.path("name").asText("");
                    if (!cName.isBlank()) containers.add(cName);
                }
            } catch (Exception ignored) {}
        }

        String targetContainer = (container != null && !container.isBlank())
                ? container
                : (containers.isEmpty() ? "" : containers.get(0));
        int safeTail = Math.max(10, Math.min(tailLines <= 0 ? 200 : tailLines, 2000));
        StringBuilder logPath = new StringBuilder("/api/v1/namespaces/")
                .append(namespace).append("/pods/").append(podName)
                .append("/log?tailLines=").append(safeTail);
        if (!targetContainer.isBlank()) {
            logPath.append("&container=").append(targetContainer);
        }

        AgentProxyPort.K8sApiResponse logResp = safeProxyGet(clusterId, logPath.toString());
        if (!is2xx(logResp)) {
            return new K8sPodLogsResponse(
                    true, namespace, podName, targetContainer, containers, "",
                    "Failed to load logs (HTTP " + logResp.statusCode() + ")"
            );
        }
        return new K8sPodLogsResponse(true, namespace, podName, targetContainer, containers, logResp.body(), null);
    }

    public K8sActionResponse deletePod(UUID clusterId, String namespace, String podName) {
        if (!agentSessionRegistry.isConnected(clusterId)) {
            return new K8sActionResponse(false, "a8s-agent is not connected.");
        }
        try {
            AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                    clusterId, "DELETE", "/api/v1/namespaces/" + namespace + "/pods/" + podName, null, "application/json"
            );
            if (is2xx(resp)) {
                return new K8sActionResponse(true, "Pod " + namespace + "/" + podName + " deleted.");
            }
            return new K8sActionResponse(false, "Delete failed with HTTP " + resp.statusCode());
        } catch (Exception ex) {
            return new K8sActionResponse(false, ex.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Generic resource operations (Edit / Delete / Scale / Restart / Trigger ...)
    // -------------------------------------------------------------------------

    public record K8sResourceResponse(boolean success, int statusCode, String message, String body) {}

    private static final String MERGE_PATCH = "application/merge-patch+json";
    private static final String STRATEGIC_PATCH = "application/strategic-merge-patch+json";

    /** Builds /api/... path for one named object (or the collection when name is blank). */
    String buildResourcePath(String kind, String namespace, String name) {
        String normalizedKind = kind == null ? "" : kind.toLowerCase(java.util.Locale.ROOT).trim();
        String basePath = RESOURCE_API_PATHS.get(normalizedKind);
        if (basePath == null) {
            throw new IllegalArgumentException("Unsupported resource kind: " + kind);
        }
        String path = basePath;
        if (!CLUSTER_SCOPED_KINDS.contains(normalizedKind)) {
            if (namespace == null || namespace.isBlank()) {
                throw new IllegalArgumentException("namespace is required for kind " + normalizedKind);
            }
            int lastSlash = basePath.lastIndexOf('/');
            path = basePath.substring(0, lastSlash) + "/namespaces/" + namespace + basePath.substring(lastSlash);
        }
        if (name != null && !name.isBlank()) {
            path = path + "/" + name;
        }
        return path;
    }

    private K8sResourceResponse toResourceResponse(AgentProxyPort.K8sApiResponse resp, String okMessage) {
        boolean ok = is2xx(resp);
        String message = ok ? okMessage : "Kubernetes API returned HTTP " + (resp == null ? 0 : resp.statusCode());
        if (!ok && resp != null && resp.body() != null && !resp.body().isBlank()) {
            try {
                String apiMessage = objectMapper.readTree(resp.body()).path("message").asText("");
                if (!apiMessage.isBlank()) message = apiMessage;
            } catch (Exception ignored) {}
        }
        return new K8sResourceResponse(ok, resp == null ? 0 : resp.statusCode(), message, resp == null ? "" : resp.body());
    }

    private K8sResourceResponse notConnected() {
        return new K8sResourceResponse(false, 503, "a8s-agent is not connected.", "");
    }

    private K8sResourceResponse badRequest(String message) {
        return new K8sResourceResponse(false, 400, message, "");
    }

    public K8sResourceResponse getResource(UUID clusterId, String kind, String namespace, String name) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        try {
            String path = buildResourcePath(kind, namespace, name);
            return toResourceResponse(safeProxyGet(clusterId, path), "OK");
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
    }

    public K8sResourceResponse updateResource(UUID clusterId, String kind, String namespace, String name, String jsonBody) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        if (jsonBody == null || jsonBody.isBlank()) return badRequest("Request body is empty.");
        try {
            String path = buildResourcePath(kind, namespace, name);
            AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                    clusterId, "PUT", path, jsonBody, "application/json");
            return toResourceResponse(resp, "Updated " + kind + " " + name);
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
    }

    public K8sResourceResponse deleteResource(UUID clusterId, String kind, String namespace, String name) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        try {
            String path = buildResourcePath(kind, namespace, name);
            AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                    clusterId, "DELETE", path, null, "application/json");
            return toResourceResponse(resp, "Deleted " + kind + " " + name);
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
    }

    public K8sResourceResponse scaleResource(UUID clusterId, String kind, String namespace, String name, int replicas) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        if (replicas < 0 || replicas > 1000) return badRequest("replicas must be between 0 and 1000.");
        String normalizedKind = kind == null ? "" : kind.toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("deployments", "statefulsets", "replicasets", "replicationcontrollers").contains(normalizedKind)) {
            return badRequest("Scale is not supported for kind " + kind);
        }
        try {
            String path = buildResourcePath(normalizedKind, namespace, name) + "/scale";
            AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                    clusterId, "PATCH", path, "{\"spec\":{\"replicas\":" + replicas + "}}", MERGE_PATCH);
            return toResourceResponse(resp, "Scaled " + name + " to " + replicas);
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
    }

    public K8sResourceResponse restartResource(UUID clusterId, String kind, String namespace, String name) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        String normalizedKind = kind == null ? "" : kind.toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("deployments", "statefulsets", "daemonsets").contains(normalizedKind)) {
            return badRequest("Restart is not supported for kind " + kind);
        }
        try {
            String path = buildResourcePath(normalizedKind, namespace, name);
            String body = "{\"spec\":{\"template\":{\"metadata\":{\"annotations\":"
                    + "{\"kubectl.kubernetes.io/restartedAt\":\"" + java.time.Instant.now() + "\"}}}}}";
            AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                    clusterId, "PATCH", path, body, STRATEGIC_PATCH);
            return toResourceResponse(resp, "Restart triggered for " + name);
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
    }

    public K8sResourceResponse setCronJobSuspend(UUID clusterId, String namespace, String name, boolean suspend) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        try {
            String path = buildResourcePath("cronjobs", namespace, name);
            AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                    clusterId, "PATCH", path, "{\"spec\":{\"suspend\":" + suspend + "}}", MERGE_PATCH);
            return toResourceResponse(resp, (suspend ? "Suspended " : "Resumed ") + name);
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        }
    }

    /** Equivalent of: kubectl create job --from=cronjob/NAME */
    public K8sResourceResponse triggerCronJob(UUID clusterId, String namespace, String name) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        try {
            AgentProxyPort.K8sApiResponse cronResp = safeProxyGet(clusterId, buildResourcePath("cronjobs", namespace, name));
            if (!is2xx(cronResp)) return toResourceResponse(cronResp, "OK");

            JsonNode cron = objectMapper.readTree(cronResp.body());
            JsonNode jobTemplate = cron.path("spec").path("jobTemplate");
            if (jobTemplate.isMissingNode()) return badRequest("CronJob has no jobTemplate.");

            com.fasterxml.jackson.databind.node.ObjectNode job = objectMapper.createObjectNode();
            job.put("apiVersion", "batch/v1");
            job.put("kind", "Job");
            com.fasterxml.jackson.databind.node.ObjectNode meta = job.putObject("metadata");
            String suffix = Long.toString(System.currentTimeMillis() / 1000, 36);
            String jobName = name.length() > 40 ? name.substring(0, 40) : name;
            meta.put("name", jobName + "-manual-" + suffix);
            meta.put("namespace", namespace);
            com.fasterxml.jackson.databind.node.ObjectNode annotations = meta.putObject("annotations");
            annotations.put("cronjob.kubernetes.io/instantiate", "manual");
            JsonNode templateLabels = jobTemplate.path("metadata").path("labels");
            if (templateLabels.isObject()) meta.set("labels", templateLabels);
            com.fasterxml.jackson.databind.node.ObjectNode ownerRef = objectMapper.createObjectNode();
            ownerRef.put("apiVersion", "batch/v1");
            ownerRef.put("kind", "CronJob");
            ownerRef.put("name", name);
            ownerRef.put("uid", cron.path("metadata").path("uid").asText(""));
            ownerRef.put("controller", true);
            meta.putArray("ownerReferences").add(ownerRef);
            job.set("spec", jobTemplate.path("spec"));

            String createPath = "/apis/batch/v1/namespaces/" + namespace + "/jobs";
            AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                    clusterId, "POST", createPath, objectMapper.writeValueAsString(job), "application/json");
            return toResourceResponse(resp, "Triggered job " + meta.path("name").asText());
        } catch (IllegalArgumentException ex) {
            return badRequest(ex.getMessage());
        } catch (Exception ex) {
            return new K8sResourceResponse(false, 500, ex.getMessage(), "");
        }
    }

    public K8sResourceResponse setNodeUnschedulable(UUID clusterId, String name, boolean unschedulable) {
        if (!agentSessionRegistry.isConnected(clusterId)) return notConnected();
        AgentProxyPort.K8sApiResponse resp = agentSessionRegistry.sendApiRequest(
                clusterId, "PATCH", "/api/v1/nodes/" + name,
                "{\"spec\":{\"unschedulable\":" + unschedulable + "}}", MERGE_PATCH);
        return toResourceResponse(resp, (unschedulable ? "Cordoned " : "Uncordoned ") + name);
    }

    /** Lists pods owned by a workload by resolving its label selector (for workload "Logs"). */
    public K8sResourceListResponse fetchWorkloadPods(UUID clusterId, String kind, String namespace, String name) {
        if (!agentSessionRegistry.isConnected(clusterId)) {
            return new K8sResourceListResponse(false, "pods", List.of(), "a8s-agent is not connected.");
        }
        try {
            AgentProxyPort.K8sApiResponse resp = safeProxyGet(clusterId, buildResourcePath(kind, namespace, name));
            if (!is2xx(resp)) {
                return new K8sResourceListResponse(true, "pods", List.of(), "Workload lookup failed: HTTP " + resp.statusCode());
            }
            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode selector = root.path("spec").path("selector");
            JsonNode matchLabels = selector.has("matchLabels") ? selector.path("matchLabels") : selector;
            List<String> parts = new ArrayList<>();
            if (matchLabels.isObject()) {
                Iterator<String> names = matchLabels.fieldNames();
                while (names.hasNext()) {
                    String key = names.next();
                    parts.add(key + "=" + matchLabels.path(key).asText(""));
                }
            }
            if (parts.isEmpty()) {
                // Job controller-uid style selectors are under spec.selector.matchLabels already; nothing to match.
                return new K8sResourceListResponse(true, "pods", List.of(), "Workload has no label selector.");
            }
            String selectorParam = java.net.URLEncoder.encode(String.join(",", parts), java.nio.charset.StandardCharsets.UTF_8);
            AgentProxyPort.K8sApiResponse podsResp = safeProxyGet(
                    clusterId, "/api/v1/namespaces/" + namespace + "/pods?labelSelector=" + selectorParam);
            if (!is2xx(podsResp)) {
                return new K8sResourceListResponse(true, "pods", List.of(), "Pod lookup failed: HTTP " + podsResp.statusCode());
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (JsonNode pod : readItems(podsResp.body())) {
                rows.add(normalizeResourceItem("pods", pod, Map.of()));
            }
            return new K8sResourceListResponse(true, "pods", rows, null);
        } catch (IllegalArgumentException ex) {
            return new K8sResourceListResponse(true, "pods", List.of(), ex.getMessage());
        } catch (Exception ex) {
            return new K8sResourceListResponse(true, "pods", List.of(), ex.getMessage());
        }
    }

    private AgentProxyPort.K8sApiResponse safeProxyGet(UUID clusterId, String path) {
        try {
            return agentSessionRegistry.sendApiRequest(clusterId, "GET", path, null, "application/json");
        } catch (Exception ex) {
            return new AgentProxyPort.K8sApiResponse(503, ex.getMessage() != null ? ex.getMessage() : "Proxy error");
        }
    }

    private static boolean is2xx(AgentProxyPort.K8sApiResponse resp) {
        return resp != null && resp.statusCode() >= 200 && resp.statusCode() < 300;
    }

    private List<JsonNode> readItems(String jsonBody) {
        List<JsonNode> list = new ArrayList<>();
        if (jsonBody == null || jsonBody.isBlank()) return list;
        try {
            JsonNode items = objectMapper.readTree(jsonBody).path("items");
            if (items.isArray()) {
                for (JsonNode item : items) list.add(item);
            }
        } catch (Exception ignored) {}
        return list;
    }

    private WorkloadStatusCount computeCronJobStatus(AgentProxyPort.K8sApiResponse resp) {
        if (!is2xx(resp)) return new WorkloadStatusCount("Cron Jobs", 0, 0, 0, 0);
        List<JsonNode> items = readItems(resp.body());
        int healthy = 0, pending = 0;
        for (JsonNode item : items) {
            boolean suspended = item.path("spec").path("suspend").asBoolean(false);
            if (suspended) pending++;
            else healthy++;
        }
        return new WorkloadStatusCount("Cron Jobs", items.size(), healthy, pending, 0);
    }

    private WorkloadStatusCount computeDeploymentStatus(AgentProxyPort.K8sApiResponse resp) {
        if (!is2xx(resp)) return new WorkloadStatusCount("Deployments", 0, 0, 0, 0);
        List<JsonNode> items = readItems(resp.body());
        int healthy = 0, pending = 0;
        for (JsonNode item : items) {
            int desired = item.path("spec").path("replicas").asInt(1);
            int ready = item.path("status").path("readyReplicas").asInt(0);
            if (desired == 0 || ready >= desired) healthy++;
            else pending++;
        }
        return new WorkloadStatusCount("Deployments", items.size(), healthy, pending, 0);
    }

    private WorkloadStatusCount computeJobStatus(AgentProxyPort.K8sApiResponse resp) {
        if (!is2xx(resp)) return new WorkloadStatusCount("Jobs", 0, 0, 0, 0);
        List<JsonNode> items = readItems(resp.body());
        int healthy = 0, pending = 0, failed = 0;
        for (JsonNode item : items) {
            int succeeded = item.path("status").path("succeeded").asInt(0);
            int failedCount = item.path("status").path("failed").asInt(0);
            int active = item.path("status").path("active").asInt(0);
            if (failedCount > 0 && succeeded == 0) failed++;
            else if (active > 0) pending++;
            else healthy++;
        }
        return new WorkloadStatusCount("Jobs", items.size(), healthy, pending, failed);
    }

    private WorkloadStatusCount computePodStatus(AgentProxyPort.K8sApiResponse resp) {
        if (!is2xx(resp)) return new WorkloadStatusCount("Pods", 0, 0, 0, 0);
        List<JsonNode> items = readItems(resp.body());
        int healthy = 0, pending = 0, failed = 0;
        for (JsonNode item : items) {
            String phase = item.path("status").path("phase").asText("");
            if ("Running".equalsIgnoreCase(phase) || "Succeeded".equalsIgnoreCase(phase)) healthy++;
            else if ("Failed".equalsIgnoreCase(phase)) failed++;
            else pending++;
        }
        return new WorkloadStatusCount("Pods", items.size(), healthy, pending, failed);
    }

    private WorkloadStatusCount computeReplicaSetStatus(AgentProxyPort.K8sApiResponse resp) {
        if (!is2xx(resp)) return new WorkloadStatusCount("Replica Sets", 0, 0, 0, 0);
        List<JsonNode> items = readItems(resp.body());
        int healthy = 0, pending = 0;
        for (JsonNode item : items) {
            int desired = item.path("spec").path("replicas").asInt(0);
            int ready = item.path("status").path("readyReplicas").asInt(0);
            if (desired == 0 || ready >= desired) healthy++;
            else pending++;
        }
        return new WorkloadStatusCount("Replica Sets", items.size(), healthy, pending, 0);
    }

    /** Why a pod does not work, when Kubernetes knows it: "Running" is also said of an app that keeps crashing. */
    static void putPodProblem(Map<String, Object> row, JsonNode status) {
        for (JsonNode container : status.path("containerStatuses")) {
            if (container.path("ready").asBoolean(false)) {
                continue;
            }
            JsonNode ended = container.path("state").path("terminated");
            if (ended.isMissingNode()) {
                ended = container.path("lastState").path("terminated");
            }
            String waiting = container.path("state").path("waiting").path("reason").asText("");
            // "Back-off" only says that it is tried again; that it ran out of memory is the reason
            String reason = "OOMKilled".equals(ended.path("reason").asText("")) || waiting.isEmpty()
                    ? ended.path("reason").asText("") : waiting;
            if (!reason.isEmpty()) {
                row.put("reason", reason);
                if (!ended.isMissingNode()) {
                    row.put("exitCode", ended.path("exitCode").asInt(0));
                }
                return;
            }
        }
        for (JsonNode condition : status.path("conditions")) {
            if ("PodScheduled".equals(condition.path("type").asText()) && "False".equals(condition.path("status").asText())) {
                row.put("reason", condition.path("reason").asText(""));
            }
        }
    }

    private Map<String, Object> normalizeResourceItem(String kind, JsonNode item, Map<String, double[]> podMetricsMap) {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        JsonNode metadata = item.path("metadata");
        JsonNode spec = item.path("spec");
        JsonNode status = item.path("status");

        String name = metadata.path("name").asText("");
        String namespace = metadata.path("namespace").asText("");
        row.put("name", name);
        row.put("namespace", namespace);
        row.put("creationTimestamp", metadata.path("creationTimestamp").asText(""));

        Map<String, String> labels = new java.util.LinkedHashMap<>();
        if (metadata.path("labels").isObject()) {
            Iterator<String> fields = metadata.path("labels").fieldNames();
            while (fields.hasNext()) {
                String k = fields.next();
                labels.put(k, metadata.path("labels").path(k).asText(""));
            }
        }
        row.put("labels", labels);

        switch (kind) {
            case "pods" -> {
                String phase = status.path("phase").asText("Unknown");
                int restarts = 0;
                boolean ready = !status.path("containerStatuses").isEmpty() && metadata.path("deletionTimestamp").isMissingNode();
                for (JsonNode cs : status.path("containerStatuses")) {
                    restarts += cs.path("restartCount").asInt(0);
                    ready &= cs.path("ready").asBoolean(false);
                }
                putPodProblem(row, status);
                List<String> containers = new ArrayList<>();
                for (JsonNode c : spec.path("containers")) {
                    containers.add(c.path("name").asText(""));
                }
                double[] usage = podMetricsMap.getOrDefault(namespace + "/" + name, new double[]{0, 0});
                row.put("nodeName", spec.path("nodeName").asText("—"));
                row.put("status", phase);
                row.put("restarts", restarts);
                row.put("ready", ready);
                row.put("cpuUsageCores", usage[0]);
                row.put("memoryUsageBytes", Math.round(usage[1]));
                row.put("containers", containers);
            }
            case "cronjobs" -> {
                boolean suspend = spec.path("suspend").asBoolean(false);
                int active = status.path("active").isArray() ? status.path("active").size() : 0;
                row.put("schedule", spec.path("schedule").asText("—"));
                row.put("suspend", suspend);
                row.put("active", active);
                row.put("lastScheduleTime", status.path("lastScheduleTime").asText(""));
                row.put("status", suspend ? "Suspended" : "Active");
            }
            case "deployments", "statefulsets", "replicasets", "replicationcontrollers" -> {
                int desired = spec.path("replicas").asInt(0);
                int ready = status.path("readyReplicas").asInt(0);
                row.put("ready", ready + "/" + desired);
                row.put("status", (desired == 0 || ready >= desired) ? "Ready" : "Progressing");
            }
            case "daemonsets" -> {
                int desired = status.path("desiredNumberScheduled").asInt(0);
                int ready = status.path("numberReady").asInt(0);
                row.put("ready", ready + "/" + desired);
                row.put("status", ready >= desired ? "Ready" : "Updating");
            }
            case "jobs" -> {
                int succeeded = status.path("succeeded").asInt(0);
                int failed = status.path("failed").asInt(0);
                int active = status.path("active").asInt(0);
                row.put("completions", succeeded + "/" + spec.path("completions").asInt(1));
                row.put("status", failed > 0 && succeeded == 0 ? "Failed" : (active > 0 ? "Running" : "Succeeded"));
            }
            case "services" -> {
                List<String> ports = new ArrayList<>();
                for (JsonNode p : spec.path("ports")) {
                    String portStr = p.path("port").asText("") + "/" + p.path("protocol").asText("TCP");
                    if (!p.path("nodePort").isMissingNode() && p.path("nodePort").asInt(0) > 0) {
                        portStr += ":" + p.path("nodePort").asInt();
                    }
                    ports.add(portStr);
                }
                row.put("type", spec.path("type").asText("ClusterIP"));
                row.put("clusterIP", spec.path("clusterIP").asText("—"));
                row.put("ports", String.join(", ", ports));
                row.put("status", "Active");
            }
            case "ingresses" -> {
                List<String> hosts = new ArrayList<>();
                for (JsonNode r : spec.path("rules")) {
                    String h = r.path("host").asText("");
                    if (!h.isBlank()) hosts.add(h);
                }
                row.put("hosts", hosts.isEmpty() ? "*" : String.join(", ", hosts));
                row.put("className", spec.path("ingressClassName").asText("—"));
                row.put("status", "Active");
            }
            case "persistentvolumeclaims" -> {
                row.put("status", status.path("phase").asText("Pending"));
                row.put("volumeName", spec.path("volumeName").asText("—"));
                row.put("storageClass", spec.path("storageClassName").asText("—"));
                row.put("capacity", status.path("capacity").path("storage").asText(
                        spec.path("resources").path("requests").path("storage").asText("—")
                ));
            }
            case "persistentvolumes" -> {
                row.put("status", status.path("phase").asText("Available"));
                row.put("storageClass", spec.path("storageClassName").asText("—"));
                row.put("capacity", spec.path("capacity").path("storage").asText("—"));
                row.put("reclaimPolicy", spec.path("persistentVolumeReclaimPolicy").asText("—"));
            }
            case "storageclasses" -> {
                row.put("provisioner", item.path("provisioner").asText("—"));
                row.put("reclaimPolicy", item.path("reclaimPolicy").asText("Delete"));
                row.put("volumeBindingMode", item.path("volumeBindingMode").asText("Immediate"));
                row.put("status", "Active");
            }
            case "configmaps", "secrets" -> {
                List<String> keys = new ArrayList<>();
                if (item.path("data").isObject()) {
                    item.path("data").fieldNames().forEachRemaining(keys::add);
                }
                row.put("type", "secrets".equals(kind) ? item.path("type").asText("Opaque") : "ConfigMap");
                row.put("keys", keys);
                row.put("keyCount", keys.size());
                row.put("status", "Active");
            }
            case "namespaces" -> row.put("status", status.path("phase").asText("Active"));
            case "nodes" -> {
                boolean ready = false;
                for (JsonNode c : status.path("conditions")) {
                    if ("Ready".equalsIgnoreCase(c.path("type").asText())) {
                        ready = "True".equalsIgnoreCase(c.path("status").asText());
                        break;
                    }
                }
                row.put("status", ready ? "Ready" : "NotReady");
                row.put("unschedulable", spec.path("unschedulable").asBoolean(false));
                row.put("version", status.path("nodeInfo").path("kubeletVersion").asText("—"));
            }
            case "clusterroles", "roles" -> {
                row.put("rulesCount", item.path("rules").isArray() ? item.path("rules").size() : 0);
                row.put("status", "Active");
            }
            case "clusterrolebindings", "rolebindings" -> {
                JsonNode roleRef = item.path("roleRef");
                row.put("roleRef", roleRef.path("kind").asText("") + "/" + roleRef.path("name").asText("—"));
                row.put("subjectsCount", item.path("subjects").isArray() ? item.path("subjects").size() : 0);
                row.put("status", "Active");
            }
            case "ingressclasses" -> {
                row.put("controller", spec.path("controller").asText("—"));
                String isDefault = metadata.path("annotations").path("ingressclass.kubernetes.io/is-default-class").asText("false");
                row.put("isDefault", "true".equalsIgnoreCase(isDefault) ? "Yes" : "No");
                row.put("status", "Active");
            }
            case "networkpolicies" -> {
                List<String> policyTypes = new ArrayList<>();
                for (JsonNode pt : spec.path("policyTypes")) {
                    policyTypes.add(pt.asText(""));
                }
                row.put("policyTypes", policyTypes.isEmpty() ? "Ingress" : String.join(", ", policyTypes));
                row.put("podSelector", spec.path("podSelector").path("matchLabels").isObject()
                        && spec.path("podSelector").path("matchLabels").size() > 0
                        ? spec.path("podSelector").path("matchLabels").toString()
                        : "All Pods");
                row.put("status", "Active");
            }
            case "serviceaccounts" -> {
                row.put("secretsCount", item.path("secrets").isArray() ? item.path("secrets").size() : 0);
                row.put("status", "Active");
            }
            case "crds" -> {
                row.put("group", spec.path("group").asText("—"));
                row.put("scope", spec.path("scope").asText("Namespaced"));
                row.put("kindName", spec.path("names").path("kind").asText("—"));
                row.put("status", "Established");
            }
            case "events" -> {
                row.put("type", item.path("type").asText("Normal"));
                row.put("reason", item.path("reason").asText("—"));
                row.put("message", item.path("message").asText(""));
                row.put("involvedObject", item.path("involvedObject").path("kind").asText("") + "/" + item.path("involvedObject").path("name").asText(""));
                row.put("count", item.path("count").asInt(1));
                row.put("lastTimestamp", item.path("lastTimestamp").asText(item.path("eventTime").asText("")));
                row.put("status", item.path("type").asText("Normal"));
            }
            default -> row.put("status", "Active");
        }
        return row;
    }
}

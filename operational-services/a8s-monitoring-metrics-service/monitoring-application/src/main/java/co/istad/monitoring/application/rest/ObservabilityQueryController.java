package co.istad.monitoring.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Slf4j
@RestController
@RequestMapping("/api/v1/monitoring")
public class ObservabilityQueryController {

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    @Value("${monitoring.prometheus-url:https://prometheus.seang.shop}")
    private String prometheusBaseUrl;

    @Value("${monitoring.grafana-url:https://grafana.seang.shop}")
    private String grafanaBaseUrl;

    @Value("${monitoring.grafana-user:admin}")
    private String grafanaUser;

    @Value("${monitoring.grafana-password:}")
    private String grafanaPassword;

    @Value("${monitoring.alertmanager-url:https://alertmanager.seang.shop}")
    private String alertmanagerBaseUrl;

    @Value("${monitoring.opensearch-url:https://opensearch.seang.shop}")
    private String opensearchBaseUrl;

    @Value("${monitoring.opensearch-user:admin}")
    private String opensearchUser;

    @Value("${monitoring.opensearch-password:}")
    private String opensearchPassword;

    @Value("${a8s.security.workspace-verify-base-url:http://localhost:8080}")
    private String gatewayBaseUrl;

    private record CachedTenantScope(Set<String> namespaces, String usernamePrefixRegex, Instant expiresAt) {}
    private record EffectiveScope(boolean admin, Set<String> allowedNamespaces, String namespaceRegex, String requestedNamespace) {
        boolean isNamespaceAllowed(String ns) {
            if (admin) return true;
            if (ns == null || ns.isBlank()) return false;
            if (!allowedNamespaces.isEmpty() && allowedNamespaces.contains(ns)) return true;
            return !namespaceRegex.isBlank() && ns.matches(namespaceRegex);
        }
        String promNamespaceMatcher() {
            if (admin) {
                return requestedNamespace.isBlank() ? "" : "namespace=\"" + requestedNamespace.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
            }
            if (!requestedNamespace.isBlank() && isNamespaceAllowed(requestedNamespace)) {
                return "namespace=\"" + requestedNamespace.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
            }
            if (!allowedNamespaces.isEmpty()) {
                String joined = String.join("|", allowedNamespaces.stream().map(Pattern::quote).toList());
                return "namespace=~\"" + joined.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
            }
            if (!namespaceRegex.isBlank()) {
                return "namespace=~\"" + namespaceRegex + "\"";
            }
            return "namespace=\"__no_workspace_access__\"";
        }
    }

    private final Map<String, CachedTenantScope> tenantScopeCache = new ConcurrentHashMap<>();

    public ObservabilityQueryController(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    // =========================================================================
    // 1. METRICS OVERVIEW (Prometheus: prometheus.seang.shop)
    // =========================================================================
    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> getOverview(
            Authentication authentication,
            @RequestParam(value = "namespace", required = false, defaultValue = "") String namespace,
            @RequestParam(value = "cluster", required = false, defaultValue = "") String cluster,
            @RequestParam(value = "includeSeries", required = false, defaultValue = "true") boolean includeSeries,
            @RequestParam(value = "includeProjects", required = false, defaultValue = "true") boolean includeProjects,
            @RequestParam(value = "includeNamespaceDetails", required = false, defaultValue = "true") boolean includeNamespaceDetails
    ) {
        EffectiveScope scope = resolveEffectiveScope(authentication, namespace);
        List<String> labelMatchers = new ArrayList<>();
        String nsMatcher = scope.promNamespaceMatcher();
        if (!nsMatcher.isBlank()) {
            labelMatchers.add(nsMatcher);
        }
        if (!cluster.isBlank() && !"all".equalsIgnoreCase(cluster)) {
            if ("default-cluster".equalsIgnoreCase(cluster)) {
                labelMatchers.add("cluster=~\"|default-cluster\"");
            } else {
                labelMatchers.add("cluster=\"" + escapePromLabel(cluster) + "\"");
            }
        }
        String nsFilter = String.join(",", labelMatchers);
        String nsComma = nsFilter.isEmpty() ? "" : nsFilter + ",";

        double cpuCores = queryPromScalar("sum(rate(container_cpu_usage_seconds_total{" + nsComma + "container!=\"\",container!=\"POD\"}[5m]))");
        double memoryBytes = queryPromScalar("sum(container_memory_working_set_bytes{" + nsComma + "container!=\"\",container!=\"POD\"})");
        double netRx = queryPromScalar("sum(rate(container_network_receive_bytes_total{" + nsFilter + "}[5m]))");
        double netTx = queryPromScalar("sum(rate(container_network_transmit_bytes_total{" + nsFilter + "}[5m]))");
        int runningPods = (int) Math.round(queryPromScalar("count(kube_pod_status_phase{" + nsComma + "phase=\"Running\"} == 1)"));
        int pendingPods = (int) Math.round(queryPromScalar("count(kube_pod_status_phase{" + nsComma + "phase=\"Pending\"} == 1)"));
        int failedPods = (int) Math.round(queryPromScalar("count(kube_pod_status_phase{" + nsComma + "phase=\"Failed\"} == 1)"));
        int restartsLastHour = (int) Math.round(queryPromScalar("sum(increase(kube_pod_container_status_restarts_total{" + nsFilter + "}[1h]))"));
        int totalPods = runningPods + pendingPods + failedPods;

        // Latency percentiles (p50/p95/p99) from Traefik/HTTP histograms in Prometheus
        double p50Ms = queryPromScalar("histogram_quantile(0.50, sum(rate(traefik_service_request_duration_seconds_bucket[5m])) by (le)) * 1000");
        double p95Ms = queryPromScalar("histogram_quantile(0.95, sum(rate(traefik_service_request_duration_seconds_bucket[5m])) by (le)) * 1000");
        double p99Ms = queryPromScalar("histogram_quantile(0.99, sum(rate(traefik_service_request_duration_seconds_bucket[5m])) by (le)) * 1000");
        double errorRate = queryPromScalar(
                "100 * (sum(rate(traefik_service_requests_total{code=~\"5..\"}[5m])) / clamp_min(sum(rate(traefik_service_requests_total[5m])), 1))"
        );

        Map<String, Object> nsMetrics = new LinkedHashMap<>();
        nsMetrics.put("totalPods", totalPods);
        nsMetrics.put("runningPods", runningPods);
        nsMetrics.put("pendingPods", pendingPods);
        nsMetrics.put("failedPods", failedPods);
        nsMetrics.put("cpuCores", round4(cpuCores));
        nsMetrics.put("memoryBytes", Math.round(memoryBytes));
        nsMetrics.put("restartsLastHour", restartsLastHour);
        nsMetrics.put("networkReceiveBytesPerSecond", round2(netRx));
        nsMetrics.put("networkTransmitBytesPerSecond", round2(netTx));
        nsMetrics.put("cpuRequestsUsed", round4(cpuCores));
        nsMetrics.put("cpuRequestsLimit", 4.0);
        nsMetrics.put("memoryRequestsUsed", Math.round(memoryBytes));
        nsMetrics.put("memoryRequestsLimit", 8L * 1024 * 1024 * 1024);
        nsMetrics.put("storageRequestsUsed", 0L);
        nsMetrics.put("storageRequestsLimit", 15L * 1024 * 1024 * 1024);
        nsMetrics.put("cpuLimitsUsed", round4(cpuCores));
        nsMetrics.put("cpuLimitsLimit", 4.0);
        nsMetrics.put("memoryLimitsUsed", Math.round(memoryBytes));
        nsMetrics.put("memoryLimitsLimit", 8L * 1024 * 1024 * 1024);

        List<Map<String, Object>> clusters = queryClustersFromProm();
        List<Map<String, Object>> namespaceSeries = includeSeries
                ? queryNamespaceSeriesFromProm(nsComma)
                : List.of();
        List<Map<String, Object>> projects = includeProjects
                ? queryWorkloadsFromProm(nsComma)
                : List.of();

        List<Map<String, Object>> errorSparkline = queryPromRangePoints(
                "100 * (sum(rate(traefik_service_requests_total{code=~\"5..\"}[5m])) / clamp_min(sum(rate(traefik_service_requests_total[5m])), 1))",
                3600, 300
        );

        Map<String, Object> telemetry = new LinkedHashMap<>();
        telemetry.put("p50LatencyMs", round2(p50Ms));
        telemetry.put("p95LatencyMs", round2(p95Ms));
        telemetry.put("p99LatencyMs", round2(p99Ms));
        telemetry.put("errorRatePercent", round2(errorRate));
        telemetry.put("uptimePercent", failedPods == 0 ? 99.98 : round2(Math.max(0.0, 100.0 * runningPods / Math.max(1, totalPods))));
        telemetry.put("errorRateSeries", errorSparkline);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("namespace", scope.admin() ? (namespace.isBlank() ? "all" : namespace) : (scope.allowedNamespaces().isEmpty() ? "isolated" : String.join(",", scope.allowedNamespaces())));
        response.put("tenantIsolated", !scope.admin());
        response.put("generatedAt", Instant.now().toString());
        response.put("clusters", clusters);
        response.put("namespaceMetrics", nsMetrics);
        response.put("namespaceSeries", namespaceSeries);
        response.put("projects", projects);
        response.put("telemetry", telemetry);
        return ResponseEntity.ok(response);
    }

    // =========================================================================
    // 2. STRUCTURED LOGS (Loki via Grafana Proxy + OpenSearch Error/Audit Logs)
    // =========================================================================
    @GetMapping("/logs")
    public ResponseEntity<Map<String, Object>> getCentralizedLogs(
            Authentication authentication,
            @RequestParam(value = "namespace", required = false, defaultValue = "") String namespace,
            @RequestParam(value = "cluster", required = false, defaultValue = "") String cluster,
            @RequestParam(value = "query", required = false, defaultValue = "") String query,
            @RequestParam(value = "level", required = false, defaultValue = "") String level,
            @RequestParam(value = "traceId", required = false, defaultValue = "") String traceId,
            @RequestParam(value = "source", required = false, defaultValue = "all") String source,
            @RequestParam(value = "limit", required = false, defaultValue = "50") int limit
    ) {
        EffectiveScope scope = resolveEffectiveScope(authentication, namespace);
        int clampedLimit = Math.min(Math.max(limit, 1), 200);
        List<Map<String, Object>> entries = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        String cleanCluster = "all".equalsIgnoreCase(cluster) ? "" : cluster.trim();

        if ("all".equalsIgnoreCase(source) || "loki".equalsIgnoreCase(source)) {
            fetchLokiLogs(scope, cleanCluster, query, level, traceId, clampedLimit, entries, notices);
        }
        if ("all".equalsIgnoreCase(source) || "opensearch".equalsIgnoreCase(source)) {
            fetchOpenSearchLogs(scope, cleanCluster, query, level, traceId, clampedLimit, entries, notices);
        }

        entries.sort((a, b) -> String.valueOf(b.getOrDefault("timestamp", ""))
                .compareTo(String.valueOf(a.getOrDefault("timestamp", ""))));
        if (entries.size() > clampedLimit) {
            entries = entries.subList(0, clampedLimit);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", source);
        result.put("total", entries.size());
        result.put("logs", entries);
        if (!notices.isEmpty() && entries.isEmpty()) {
            result.put("notice", String.join(" | ", notices));
        }
        return ResponseEntity.ok(result);
    }

    // =========================================================================
    // 3. DISTRIBUTED TRACES (Jaeger + Grafana Tempo)
    // =========================================================================
    @GetMapping("/traces")
    public ResponseEntity<Map<String, Object>> getTraces(
            Authentication authentication,
            @RequestParam(value = "service", required = false, defaultValue = "") String service,
            @RequestParam(value = "namespace", required = false, defaultValue = "") String namespace,
            @RequestParam(value = "cluster", required = false, defaultValue = "") String cluster,
            @RequestParam(value = "source", required = false, defaultValue = "all") String source,
            @RequestParam(value = "lookback", required = false, defaultValue = "1h") String lookback,
            @RequestParam(value = "limit", required = false, defaultValue = "30") int limit
    ) {
        EffectiveScope scope = resolveEffectiveScope(authentication, namespace);
        String effectiveNs = scope.admin()
                ? namespace
                : (!namespace.isBlank() && scope.isNamespaceAllowed(namespace)
                    ? namespace
                    : scope.allowedNamespaces().stream().findFirst().orElse(""));
        if (!scope.admin() && effectiveNs.isBlank()) {
            return ResponseEntity.ok(Map.of("source", source, "services", List.of(), "traces", List.of(),
                    "analytics", buildTraceAnalytics(List.of()), "notice", "You have no workspace yet, so there are no traces to show."));
        }
        String cleanCluster = "all".equalsIgnoreCase(cluster) ? "" : cluster.trim();
        int clampedLimit = Math.min(Math.max(limit, 1), 100);

        Set<String> serviceSet = new LinkedHashSet<>();
        Map<String, Map<String, Object>> mergedByTraceId = new LinkedHashMap<>();
        List<String> notices = new ArrayList<>();
        String selectedService = service.trim();

        boolean queryJaeger = "all".equalsIgnoreCase(source) || "jaeger".equalsIgnoreCase(source);
        boolean queryTempo = "all".equalsIgnoreCase(source) || "tempo".equalsIgnoreCase(source);

        if (queryJaeger) {
            selectedService = fetchJaegerTraces(
                    selectedService, effectiveNs, cleanCluster, lookback, clampedLimit,
                    serviceSet, mergedByTraceId, notices
            );
        }
        if (queryTempo) {
            fetchTempoTraces(
                    selectedService, effectiveNs, cleanCluster, lookback, clampedLimit,
                    serviceSet, mergedByTraceId, notices
            );
        }

        List<Map<String, Object>> traces = new ArrayList<>(mergedByTraceId.values());
        traces.sort((a, b) -> String.valueOf(b.get("startTimeIso")).compareTo(String.valueOf(a.get("startTimeIso"))));
        if (traces.size() > clampedLimit) {
            traces = traces.subList(0, clampedLimit);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", source);
        result.put("services", new ArrayList<>(serviceSet));
        if (!selectedService.isBlank()) {
            result.put("selectedService", selectedService);
        }
        result.put("traces", traces);
        result.put("analytics", buildTraceAnalytics(traces));
        if (traces.isEmpty()) {
            result.put("notice", !notices.isEmpty()
                    ? String.join(" | ", notices)
                    : "No application traces recorded yet. Send HTTP traffic to an OpenTelemetry-instrumented service to see live traces.");
        }
        return ResponseEntity.ok(result);
    }

    private String fetchJaegerTraces(
            String requestedService, String effectiveNs, String cluster, String lookback, int limit,
            Set<String> serviceSet, Map<String, Map<String, Object>> mergedByTraceId, List<String> notices
    ) {
        // Through Grafana, like Tempo: Jaeger has no users of its own, so its public address needs a login
        String grafanaBase = grafanaBaseUrl.replaceAll("/+$", "");
        String basicAuth = buildBasicAuth(grafanaUser, grafanaPassword);
        String base = grafanaBase;
        String targetService = requestedService;
        try {
            String jaegerUid = findGrafanaDatasourceUid(grafanaBase, basicAuth, "jaeger");
            if (jaegerUid == null || jaegerUid.isBlank()) {
                notices.add("Jaeger datasource not found in Grafana.");
                return targetService;
            }
            base = grafanaBase + "/api/datasources/proxy/uid/" + jaegerUid;
            HttpRequest svcReq = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/services"))
                    .header("Authorization", basicAuth)
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> svcRes = httpClient.send(svcReq, HttpResponse.BodyHandlers.ofString());

            if (svcRes.statusCode() < 200 || svcRes.statusCode() >= 300) {
                notices.add("Jaeger returned HTTP " + svcRes.statusCode());
                return targetService;
            }

            JsonNode svcRoot = objectMapper.readTree(svcRes.body());
            List<String> allServices = new ArrayList<>();
            if (svcRoot.has("data") && svcRoot.get("data").isArray()) {
                for (JsonNode n : svcRoot.get("data")) {
                    String s = n.asText("");
                    if (!s.isBlank() && !"jaeger-all-in-one".equals(s) && !"jaeger-query".equals(s)) {
                        allServices.add(s);
                        // This list holds the services of every customer
                        if (effectiveNs.isBlank()) serviceSet.add(s);
                    }
                }
            }

            List<String> scopedServices = effectiveNs.isBlank()
                    ? allServices
                    : allServices.stream()
                    .filter(s -> s.toLowerCase(Locale.ROOT).contains(effectiveNs.toLowerCase(Locale.ROOT)))
                    .toList();

            if (targetService.isBlank()) {
                targetService = !scopedServices.isEmpty() ? scopedServices.get(0) : (!allServices.isEmpty() ? allServices.get(0) : "");
            }
            if (targetService.isBlank()) {
                return "";
            }

            StringBuilder urlBuilder = new StringBuilder(base).append("/api/traces")
                    .append("?service=").append(URLEncoder.encode(targetService, StandardCharsets.UTF_8))
                    .append("&lookback=").append(URLEncoder.encode(lookback, StandardCharsets.UTF_8))
                    .append("&limit=").append(limit);
            Map<String, String> tagsMap = new LinkedHashMap<>();
            if (!effectiveNs.isBlank()) tagsMap.put("k8s.namespace.name", effectiveNs);
            if (!cluster.isBlank() && !"default-cluster".equalsIgnoreCase(cluster)) tagsMap.put("k8s.cluster.name", cluster);
            if (!tagsMap.isEmpty()) {
                urlBuilder.append("&tags=").append(URLEncoder.encode(objectMapper.writeValueAsString(tagsMap), StandardCharsets.UTF_8));
            }

            HttpRequest traceReq = HttpRequest.newBuilder()
                    .uri(URI.create(urlBuilder.toString()))
                    .header("Authorization", basicAuth)
                    .timeout(Duration.ofSeconds(6))
                    .GET()
                    .build();
            HttpResponse<String> traceRes = httpClient.send(traceReq, HttpResponse.BodyHandlers.ofString());

            if (traceRes.statusCode() < 200 || traceRes.statusCode() >= 300) {
                notices.add("Jaeger traces query returned HTTP " + traceRes.statusCode());
                return targetService;
            }

            JsonNode traceRoot = objectMapper.readTree(traceRes.body());
            if (traceRoot.has("data") && traceRoot.get("data").isArray()) {
                for (JsonNode t : traceRoot.get("data")) {
                    JsonNode spans = t.path("spans");
                    JsonNode processes = t.path("processes");
                    if (!spans.isArray() || spans.isEmpty()) continue;

                    JsonNode rootSpan = spans.get(0);
                    long minStart = Long.MAX_VALUE;
                    long maxEnd = 0;
                    boolean hasError = false;
                    List<Map<String, Object>> spanWaterfall = new ArrayList<>();

                    for (JsonNode sp : spans) {
                        long st = sp.path("startTime").asLong(0);
                        long dur = sp.path("duration").asLong(0);
                        if (st > 0 && st < minStart) {
                            minStart = st;
                            rootSpan = sp;
                        }
                        if (st + dur > maxEnd) maxEnd = st + dur;

                        boolean spanErr = false;
                        JsonNode tags = sp.path("tags");
                        if (tags.isArray()) {
                            for (JsonNode tag : tags) {
                                String k = tag.path("key").asText("");
                                if ("error".equals(k) && tag.path("value").asBoolean(false)) {
                                    hasError = true;
                                    spanErr = true;
                                }
                                if ("http.status_code".equals(k) && tag.path("value").asInt(0) >= 500) {
                                    hasError = true;
                                    spanErr = true;
                                }
                            }
                        }

                        if (spanWaterfall.size() < 20) {
                            String procId = sp.path("processID").asText("");
                            String svcName = processes.path(procId).path("serviceName").asText(targetService);
                            Map<String, Object> spItem = new LinkedHashMap<>();
                            spItem.put("spanId", sp.path("spanID").asText(""));
                            spItem.put("serviceName", svcName);
                            spItem.put("operationName", sp.path("operationName").asText("span"));
                            spItem.put("startOffsetUs", st);
                            spItem.put("durationMs", Math.round((dur / 1000.0) * 100.0) / 100.0);
                            spItem.put("hasError", spanErr);
                            spanWaterfall.add(spItem);
                        }
                    }

                    long totalDurationUs = (maxEnd > minStart && minStart < Long.MAX_VALUE)
                            ? (maxEnd - minStart)
                            : rootSpan.path("duration").asLong(0);
                    for (Map<String, Object> spItem : spanWaterfall) {
                        long rawSt = ((Number) spItem.get("startOffsetUs")).longValue();
                        double offsetMs = minStart < Long.MAX_VALUE ? Math.max(0, (rawSt - minStart) / 1000.0) : 0.0;
                        spItem.put("startOffsetMs", round2(offsetMs));
                        spItem.remove("startOffsetUs");
                    }
                    spanWaterfall.sort(Comparator.comparingDouble(a -> ((Number) a.get("startOffsetMs")).doubleValue()));

                    String procId = rootSpan.path("processID").asText("");
                    String rootSvc = processes.path(procId).path("serviceName").asText(targetService);
                    Instant startInstant = (minStart > 0 && minStart < Long.MAX_VALUE)
                            ? Instant.ofEpochMilli(minStart / 1000)
                            : Instant.now();

                    String traceId = t.path("traceID").asText("");
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("traceId", traceId);
                    item.put("source", "jaeger");
                    item.put("serviceName", rootSvc);
                    item.put("operationName", rootSpan.path("operationName").asText("HTTP Request"));
                    item.put("durationMs", Math.round((totalDurationUs / 1000.0) * 100.0) / 100.0);
                    item.put("spanCount", spans.size());
                    item.put("hasError", hasError);
                    item.put("startTimeIso", startInstant.toString());
                    item.put("spans", spanWaterfall);
                    mergedByTraceId.putIfAbsent(traceId, item);
                }
            }
        } catch (Exception ex) {
            log.warn("Failed querying Jaeger traces from {}: {}", base, ex.getMessage());
            notices.add("Jaeger unavailable: " + ex.getMessage());
        }
        return targetService;
    }

    private void fetchTempoTraces(
            String requestedService, String effectiveNs, String cluster, String lookback, int limit,
            Set<String> serviceSet, Map<String, Map<String, Object>> mergedByTraceId, List<String> notices
    ) {
        String grafanaBase = grafanaBaseUrl.replaceAll("/+$", "");
        String basicAuth = buildBasicAuth(grafanaUser, grafanaPassword);
        try {
            String tempoUid = findGrafanaDatasourceUid(grafanaBase, basicAuth, "tempo");
            if (tempoUid == null || tempoUid.isBlank()) {
                notices.add("Tempo datasource not found in Grafana.");
                return;
            }

            long endSec = Instant.now().getEpochSecond();
            long startSec = endSec - parseLookbackSeconds(lookback);

            StringBuilder searchUrl = new StringBuilder(grafanaBase)
                    .append("/api/datasources/proxy/uid/").append(tempoUid)
                    .append("/api/search?limit=").append(limit)
                    .append("&start=").append(startSec)
                    .append("&end=").append(endSec);

            List<String> tagFilters = new ArrayList<>();
            if (!requestedService.isBlank()) {
                tagFilters.add("service.name=\"" + requestedService.replace("\"", "") + "\"");
            }
            if (!effectiveNs.isBlank()) {
                tagFilters.add("k8s.namespace.name=\"" + effectiveNs.replace("\"", "") + "\"");
            }
            if (!cluster.isBlank() && !"default-cluster".equalsIgnoreCase(cluster)) {
                tagFilters.add("k8s.cluster.name=\"" + cluster.replace("\"", "") + "\"");
            }
            if (!tagFilters.isEmpty()) {
                searchUrl.append("&tags=").append(URLEncoder.encode(String.join(" ", tagFilters), StandardCharsets.UTF_8));
            }

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(searchUrl.toString()))
                    .header("Authorization", basicAuth)
                    .timeout(Duration.ofSeconds(6))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                notices.add("Tempo returned HTTP " + res.statusCode());
                return;
            }

            JsonNode root = objectMapper.readTree(res.body());
            JsonNode tracesNode = root.path("traces");
            if (tracesNode.isArray()) {
                for (JsonNode t : tracesNode) {
                    String traceId = t.path("traceID").asText("");
                    if (traceId.isBlank()) continue;
                    String rootSvc = t.path("rootServiceName").asText("unknown-service");
                    String rootOp = t.path("rootTraceName").asText("HTTP Request");
                    long startNs = t.path("startTimeUnixNano").asLong(0);
                    double durationMs = t.path("durationMs").asDouble(0.0);
                    serviceSet.add(rootSvc);

                    int spanCount = 1;
                    boolean hasError = false;
                    List<Map<String, Object>> spanWaterfall = new ArrayList<>();

                    // Fetch span details for top traces not already loaded from Jaeger
                    if (!mergedByTraceId.containsKey(traceId) && mergedByTraceId.size() < 15) {
                        List<Map<String, Object>> fetchedSpans = fetchTempoTraceSpans(grafanaBase, basicAuth, tempoUid, traceId);
                        if (!fetchedSpans.isEmpty()) {
                            spanWaterfall = fetchedSpans;
                            spanCount = fetchedSpans.size();
                            hasError = fetchedSpans.stream().anyMatch(s -> Boolean.TRUE.equals(s.get("hasError")));
                        }
                    }

                    if (spanWaterfall.isEmpty()) {
                        Map<String, Object> fallbackSpan = new LinkedHashMap<>();
                        fallbackSpan.put("spanId", traceId.substring(0, Math.min(8, traceId.length())));
                        fallbackSpan.put("serviceName", rootSvc);
                        fallbackSpan.put("operationName", rootOp);
                        fallbackSpan.put("startOffsetMs", 0.0);
                        fallbackSpan.put("durationMs", round2(durationMs));
                        fallbackSpan.put("hasError", false);
                        spanWaterfall.add(fallbackSpan);
                    }

                    Instant startInstant = startNs > 0
                            ? Instant.ofEpochMilli(startNs / 1_000_000L)
                            : Instant.now();

                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("traceId", traceId);
                    item.put("source", "tempo");
                    item.put("serviceName", rootSvc);
                    item.put("operationName", rootOp);
                    item.put("durationMs", round2(durationMs));
                    item.put("spanCount", spanCount);
                    item.put("hasError", hasError);
                    item.put("startTimeIso", startInstant.toString());
                    item.put("spans", spanWaterfall);
                    mergedByTraceId.putIfAbsent(traceId, item);
                }
            }
        } catch (Exception ex) {
            log.debug("Tempo trace query note: {}", ex.getMessage());
            notices.add("Tempo unavailable: " + ex.getMessage());
        }
    }

    private List<Map<String, Object>> fetchTempoTraceSpans(
            String grafanaBase, String basicAuth, String tempoUid, String traceId
    ) {
        List<Map<String, Object>> spansOut = new ArrayList<>();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(grafanaBase + "/api/datasources/proxy/uid/" + tempoUid + "/api/traces/" + traceId))
                    .header("Authorization", basicAuth)
                    .timeout(Duration.ofSeconds(4))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() < 200 || res.statusCode() >= 300) return spansOut;

            JsonNode root = objectMapper.readTree(res.body());
            JsonNode batches = root.path("batches");
            if (!batches.isArray()) return spansOut;

            long minStartNs = Long.MAX_VALUE;
            List<Map<String, Object>> rawList = new ArrayList<>();
            for (JsonNode batch : batches) {
                String svcName = "service";
                for (JsonNode attr : batch.path("resource").path("attributes")) {
                    if ("service.name".equals(attr.path("key").asText(""))) {
                        svcName = attr.path("value").path("stringValue").asText("service");
                        break;
                    }
                }
                for (JsonNode scopeSpan : batch.path("scopeSpans")) {
                    for (JsonNode sp : scopeSpan.path("spans")) {
                        long stNs = sp.path("startTimeUnixNano").asLong(0);
                        long endNs = sp.path("endTimeUnixNano").asLong(stNs);
                        if (stNs > 0 && stNs < minStartNs) minStartNs = stNs;
                        boolean err = sp.path("status").path("code").asText("").contains("ERROR")
                                || sp.path("status").path("code").asInt(0) == 2;
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("spanId", sp.path("spanId").asText(""));
                        row.put("serviceName", svcName);
                        row.put("operationName", sp.path("name").asText("span"));
                        row.put("startNs", stNs);
                        row.put("durationMs", round2(Math.max(0, endNs - stNs) / 1_000_000.0));
                        row.put("hasError", err);
                        rawList.add(row);
                    }
                }
            }

            for (Map<String, Object> row : rawList) {
                long stNs = ((Number) row.get("startNs")).longValue();
                double offsetMs = (minStartNs < Long.MAX_VALUE && stNs >= minStartNs)
                        ? round2((stNs - minStartNs) / 1_000_000.0)
                        : 0.0;
                row.put("startOffsetMs", offsetMs);
                row.remove("startNs");
                spansOut.add(row);
                if (spansOut.size() >= 20) break;
            }
            spansOut.sort(Comparator.comparingDouble(a -> ((Number) a.get("startOffsetMs")).doubleValue()));
        } catch (Exception ignored) {
        }
        return spansOut;
    }

    private Map<String, Object> buildTraceAnalytics(List<Map<String, Object>> traces) {
        Map<String, Object> analytics = new LinkedHashMap<>();
        if (traces.isEmpty()) {
            analytics.put("p50Ms", 0.0);
            analytics.put("p95Ms", 0.0);
            analytics.put("p99Ms", 0.0);
            analytics.put("errorRatePercent", 0.0);
            analytics.put("avgSpansPerTrace", 0.0);
            analytics.put("timeSeries", List.of());
            analytics.put("topOperations", List.of());
            return analytics;
        }

        List<Double> durations = traces.stream()
                .map(t -> ((Number) t.getOrDefault("durationMs", 0.0)).doubleValue())
                .sorted()
                .toList();
        int n = durations.size();
        double p50 = durations.get((int) Math.min(n - 1, Math.floor(0.50 * (n - 1))));
        double p95 = durations.get((int) Math.min(n - 1, Math.floor(0.95 * (n - 1))));
        double p99 = durations.get((int) Math.min(n - 1, Math.floor(0.99 * (n - 1))));
        long errorCount = traces.stream().filter(t -> Boolean.TRUE.equals(t.get("hasError"))).count();
        double totalSpans = traces.stream().mapToDouble(t -> ((Number) t.getOrDefault("spanCount", 1)).doubleValue()).sum();

        // Bucket by minute for AreaChart
        Map<String, List<Map<String, Object>>> buckets = new LinkedHashMap<>();
        List<Map<String, Object>> chronological = new ArrayList<>(traces);
        chronological.sort(Comparator.comparing(t -> String.valueOf(t.getOrDefault("startTimeIso", ""))));
        for (Map<String, Object> t : chronological) {
            String iso = String.valueOf(t.getOrDefault("startTimeIso", ""));
            String label = iso.length() >= 16 ? iso.substring(11, 16) : iso;
            buckets.computeIfAbsent(label, k -> new ArrayList<>()).add(t);
        }

        List<Map<String, Object>> timeSeries = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> entry : buckets.entrySet()) {
            List<Map<String, Object>> grp = entry.getValue();
            List<Double> durs = grp.stream()
                    .map(x -> ((Number) x.getOrDefault("durationMs", 0.0)).doubleValue())
                    .sorted()
                    .toList();
            double bP50 = durs.get((int) Math.floor(0.50 * (durs.size() - 1)));
            double bP95 = durs.get((int) Math.floor(0.95 * (durs.size() - 1)));
            long bErr = grp.stream().filter(x -> Boolean.TRUE.equals(x.get("hasError"))).count();

            Map<String, Object> pt = new LinkedHashMap<>();
            pt.put("time", entry.getKey());
            pt.put("p50Ms", round2(bP50));
            pt.put("p95Ms", round2(bP95));
            pt.put("count", grp.size());
            pt.put("errors", bErr);
            timeSeries.add(pt);
        }

        // Top slowest operations
        Map<String, List<Double>> opDurations = new LinkedHashMap<>();
        for (Map<String, Object> t : traces) {
            String op = t.getOrDefault("serviceName", "svc") + " · " + t.getOrDefault("operationName", "op");
            opDurations.computeIfAbsent(op, k -> new ArrayList<>())
                    .add(((Number) t.getOrDefault("durationMs", 0.0)).doubleValue());
        }
        List<Map<String, Object>> topOperations = opDurations.entrySet().stream()
                .map(e -> {
                    double avg = e.getValue().stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("operation", e.getKey());
                    m.put("avgDurationMs", round2(avg));
                    m.put("count", e.getValue().size());
                    return m;
                })
                .sorted((a, b) -> Double.compare((Double) b.get("avgDurationMs"), (Double) a.get("avgDurationMs")))
                .limit(7)
                .toList();

        analytics.put("p50Ms", round2(p50));
        analytics.put("p95Ms", round2(p95));
        analytics.put("p99Ms", round2(p99));
        analytics.put("errorRatePercent", round2((errorCount * 100.0) / n));
        analytics.put("avgSpansPerTrace", round2(totalSpans / n));
        analytics.put("timeSeries", timeSeries);
        analytics.put("topOperations", topOperations);
        return analytics;
    }

    private long parseLookbackSeconds(String lookback) {
        if (lookback == null || lookback.isBlank()) return 3600L;
        return switch (lookback.trim().toLowerCase(Locale.ROOT)) {
            case "15m" -> 900L;
            case "6h" -> 21600L;
            case "24h" -> 86400L;
            default -> 3600L;
        };
    }

    // =========================================================================
    // 4. CONTINUOUS PROFILES (Pyroscope via Grafana Proxy)
    // =========================================================================
    @GetMapping("/profiles")
    public ResponseEntity<Map<String, Object>> getProfiles(
            Authentication authentication,
            @RequestParam(value = "namespace", required = false, defaultValue = "") String namespace
    ) {
        EffectiveScope scope = resolveEffectiveScope(authentication, namespace);
        String base = grafanaBaseUrl.replaceAll("/+$", "");
        String basicAuth = buildBasicAuth(grafanaUser, grafanaPassword);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "pyroscope");

        try {
            String pyroDsUid = findGrafanaDatasourceUid(base, basicAuth, "pyroscope");
            if (pyroDsUid == null || pyroDsUid.isBlank()) {
                result.put("profiles", List.of());
                result.put("notice", "No Pyroscope datasource found in Central Grafana.");
                return ResponseEntity.ok(result);
            }

            long nowMs = System.currentTimeMillis();
            long startMs = nowMs - 60L * 60L * 1000L;

            Map<String, Object> bodyMap = new LinkedHashMap<>();
            bodyMap.put("start", startMs);
            bodyMap.put("end", nowMs);
            bodyMap.put("name", "service_name");

            HttpRequest seriesReq = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/datasources/proxy/uid/" + pyroDsUid + "/querier.v1.QuerierService/LabelValues"))
                    .header("Authorization", basicAuth)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(7))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(bodyMap)))
                    .build();
            HttpResponse<String> seriesRes = httpClient.send(seriesReq, HttpResponse.BodyHandlers.ofString());

            List<Map<String, Object>> profiles = new ArrayList<>();
            if (seriesRes.statusCode() >= 200 && seriesRes.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(seriesRes.body());
                JsonNode names = root.path("names");
                if (names.isArray()) {
                    for (JsonNode n : names) {
                        String raw = n.asText("").trim();
                        if (raw.isBlank()) continue;
                        String ns = "default";
                        String svc = raw;
                        int slash = raw.indexOf('/');
                        if (slash > 0) {
                            ns = raw.substring(0, slash);
                            svc = raw.substring(slash + 1);
                        }
                        if (!scope.isNamespaceAllowed(ns)) continue;
                        if (!namespace.isBlank() && !ns.equals(namespace)) continue;

                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("serviceName", svc);
                        item.put("namespace", ns);
                        item.put("cluster", "cluster");
                        item.put("profileType", "process_cpu:cpu");
                        item.put("status", "ACTIVE");
                        profiles.add(item);
                    }
                }
            }
            result.put("profiles", profiles);
            if (profiles.isEmpty()) {
                result.put("notice", "No eBPF CPU profile series found in the last 1 hour for this workspace.");
            }
            return ResponseEntity.ok(result);
        } catch (Exception ex) {
            log.warn("Failed querying Pyroscope profiles via Grafana {}: {}", base, ex.getMessage());
            result.put("profiles", List.of());
            result.put("notice", "Unable to reach Pyroscope via Grafana: " + ex.getMessage());
            return ResponseEntity.ok(result);
        }
    }

    // =========================================================================
    // 5. INCIDENT ALERTS (Alertmanager: alertmanager.seang.shop)
    // =========================================================================
    @GetMapping("/alerts")
    public ResponseEntity<Map<String, Object>> getAlerts(
            Authentication authentication,
            @RequestParam(value = "namespace", required = false, defaultValue = "") String namespace,
            @RequestParam(value = "cluster", required = false, defaultValue = "") String cluster
    ) {
        EffectiveScope scope = resolveEffectiveScope(authentication, namespace);
        String base = alertmanagerBaseUrl.replaceAll("/+$", "");
        String cleanCluster = "all".equalsIgnoreCase(cluster) ? "" : cluster.trim();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", "alertmanager");

        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/v2/alerts"))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                result.put("activeCount", 0);
                result.put("criticalCount", 0);
                result.put("warningCount", 0);
                result.put("alerts", List.of());
                result.put("notice", "Alertmanager returned HTTP " + res.statusCode() + ".");
                return ResponseEntity.ok(result);
            }

            JsonNode root = objectMapper.readTree(res.body());
            List<Map<String, Object>> alerts = new ArrayList<>();
            int criticalCount = 0;
            int warningCount = 0;

            if (root.isArray()) {
                for (JsonNode node : root) {
                    JsonNode labels = node.path("labels");
                    JsonNode annotations = node.path("annotations");
                    String alertNs = labels.path("namespace").asText("cluster");
                    String alertCluster = labels.path("cluster").asText("default-cluster");
                    if (!scope.isNamespaceAllowed(alertNs)) {
                        continue;
                    }
                    if (!namespace.isBlank() && !alertNs.equals(namespace) && !"cluster".equals(alertNs)) {
                        continue;
                    }
                    if (!cleanCluster.isBlank() && !alertCluster.equalsIgnoreCase(cleanCluster)) {
                        continue;
                    }
                    String severity = labels.path("severity").asText("info").toLowerCase(Locale.ROOT);
                    String state = node.path("status").path("state").asText("active");
                    if ("critical".equals(severity)) criticalCount++;
                    else if ("warning".equals(severity)) warningCount++;

                    String receiver = "default";
                    JsonNode receivers = node.path("receivers");
                    if (receivers.isArray() && !receivers.isEmpty()) {
                        receiver = receivers.get(0).path("name").asText("default");
                    }

                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("fingerprint", node.path("fingerprint").asText(""));
                    item.put("alertname", labels.path("alertname").asText("UnnamedAlert"));
                    item.put("severity", severity);
                    item.put("state", state);
                    item.put("namespace", alertNs);
                    item.put("service", labels.path("service").asText(labels.path("pod").asText(labels.path("job").asText("system"))));
                    item.put("summary", annotations.path("summary").asText(annotations.path("description").asText("Alert firing")));
                    item.put("startsAt", node.path("startsAt").asText(""));
                    item.put("receiver", receiver);
                    alerts.add(item);
                }
            }

            result.put("activeCount", alerts.size());
            result.put("criticalCount", criticalCount);
            result.put("warningCount", warningCount);
            result.put("alerts", alerts);
            if (alerts.isEmpty()) {
                result.put("notice", "All systems nominal — no active alerts firing in Alertmanager.");
            }
            return ResponseEntity.ok(result);
        } catch (Exception ex) {
            log.warn("Failed querying Alertmanager at {}: {}", base, ex.getMessage());
            result.put("activeCount", 0);
            result.put("criticalCount", 0);
            result.put("warningCount", 0);
            result.put("alerts", List.of());
            result.put("notice", "Unable to reach Alertmanager at " + base + ": " + ex.getMessage());
            return ResponseEntity.ok(result);
        }
    }

    // =========================================================================
    // HELPER METHODS
    // =========================================================================

    private double queryPromScalar(String promql) {
        JsonNode results = queryPromVector(promql);
        if (results == null || !results.isArray() || results.isEmpty()) return 0.0;
        JsonNode val = results.get(0).path("value");
        if (val.isArray() && val.size() >= 2) {
            try {
                double d = Double.parseDouble(val.get(1).asText("0"));
                return Double.isFinite(d) ? d : 0.0;
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }
        return 0.0;
    }

    private JsonNode queryPromVector(String promql) {
        String base = prometheusBaseUrl.replaceAll("/+$", "");
        try {
            String url = base + "/api/v1/query?query=" + URLEncoder.encode(promql, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(res.body());
                return root.path("data").path("result");
            }
        } catch (Exception ex) {
            log.debug("Prometheus vector query failed [{}]: {}", promql, ex.getMessage());
        }
        return null;
    }

    private List<Map<String, Object>> queryPromRangePoints(String promql, long rangeSeconds, long stepSeconds) {
        String base = prometheusBaseUrl.replaceAll("/+$", "");
        List<Map<String, Object>> points = new ArrayList<>();
        try {
            long end = Instant.now().getEpochSecond();
            long start = end - rangeSeconds;
            String url = base + "/api/v1/query_range?query=" + URLEncoder.encode(promql, StandardCharsets.UTF_8)
                    + "&start=" + start + "&end=" + end + "&step=" + stepSeconds;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                JsonNode results = objectMapper.readTree(res.body()).path("data").path("result");
                if (results.isArray() && !results.isEmpty()) {
                    JsonNode values = results.get(0).path("values");
                    if (values.isArray()) {
                        for (JsonNode pair : values) {
                            if (pair.isArray() && pair.size() >= 2) {
                                long ts = pair.get(0).asLong(0);
                                double v = 0.0;
                                try {
                                    double parsed = Double.parseDouble(pair.get(1).asText("0"));
                                    v = Double.isFinite(parsed) ? parsed : 0.0;
                                } catch (NumberFormatException ignored) {
                                }
                                Map<String, Object> pt = new LinkedHashMap<>();
                                pt.put("timestamp", Instant.ofEpochSecond(ts).toString());
                                pt.put("value", round4(v));
                                points.add(pt);
                            }
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Prometheus range query failed [{}]: {}", promql, ex.getMessage());
        }
        return points;
    }

    private List<Map<String, Object>> queryClustersFromProm() {
        List<Map<String, Object>> clusters = new ArrayList<>();
        JsonNode vec = queryPromVector("count by (cluster) (up == 1)");
        if (vec != null && vec.isArray()) {
            for (JsonNode item : vec) {
                String clusterName = item.path("metric").path("cluster").asText("default-cluster");
                int upTargets = 0;
                try {
                    upTargets = (int) Math.round(Double.parseDouble(item.path("value").get(1).asText("0")));
                } catch (Exception ignored) {
                }
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("cluster", clusterName);
                c.put("upTargets", upTargets);
                c.put("nodes", Math.max(1, (int) Math.round(queryPromScalar("count(kube_node_info{cluster=\"" + escapePromLabel(clusterName) + "\"})"))));
                clusters.add(c);
            }
        }
        return clusters;
    }

    private List<Map<String, Object>> queryNamespaceSeriesFromProm(String nsComma) {
        List<Map<String, Object>> series = new ArrayList<>();
        Map<String, Object> cpuSeries = new LinkedHashMap<>();
        cpuSeries.put("key", "cpu");
        cpuSeries.put("label", "CPU Usage");
        cpuSeries.put("unit", "cores");
        cpuSeries.put("points", queryPromRangePoints(
                "sum(rate(container_cpu_usage_seconds_total{" + nsComma + "container!=\"\",container!=\"POD\"}[5m]))",
                3600, 300
        ));
        series.add(cpuSeries);

        Map<String, Object> memSeries = new LinkedHashMap<>();
        memSeries.put("key", "memory");
        memSeries.put("label", "Memory Working Set");
        memSeries.put("unit", "bytes");
        memSeries.put("points", queryPromRangePoints(
                "sum(container_memory_working_set_bytes{" + nsComma + "container!=\"\",container!=\"POD\"})",
                3600, 300
        ));
        series.add(memSeries);
        return series;
    }

    private List<Map<String, Object>> queryWorkloadsFromProm(String nsComma) {
        List<Map<String, Object>> projects = new ArrayList<>();
        JsonNode vec = queryPromVector(
                "sum by (namespace, pod) (rate(container_cpu_usage_seconds_total{" + nsComma + "container!=\"\",container!=\"POD\"}[5m]))"
        );
        if (vec != null && vec.isArray()) {
            Map<String, Map<String, Object>> grouped = new LinkedHashMap<>();
            for (JsonNode item : vec) {
                String ns = item.path("metric").path("namespace").asText("default");
                String pod = item.path("metric").path("pod").asText("workload");
                double cpu = 0.0;
                try {
                    cpu = Double.parseDouble(item.path("value").get(1).asText("0"));
                } catch (Exception ignored) {
                }
                String workload = pod.replaceAll("-[a-z0-9]{8,10}-[a-z0-9]{5}$", "");
                String key = ns + "::" + workload;
                double finalCpu = Double.isFinite(cpu) ? cpu : 0.0;
                grouped.compute(key, (k, existing) -> {
                    if (existing == null) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", key);
                        m.put("name", workload);
                        m.put("kind", "WORKLOAD");
                        m.put("status", "RUNNING");
                        m.put("namespace", ns);
                        m.put("totalPods", 1);
                        m.put("runningPods", 1);
                        m.put("pendingPods", 0);
                        m.put("failedPods", 0);
                        m.put("cpuCores", round4(finalCpu));
                        m.put("memoryBytes", 0L);
                        m.put("restartsLastHour", 0);
                        return m;
                    } else {
                        existing.put("totalPods", ((Integer) existing.get("totalPods")) + 1);
                        existing.put("runningPods", ((Integer) existing.get("runningPods")) + 1);
                        existing.put("cpuCores", round4(((Double) existing.get("cpuCores")) + finalCpu));
                        return existing;
                    }
                });
            }
            projects.addAll(grouped.values());
            if (projects.size() > 30) {
                projects = projects.subList(0, 30);
            }
        }
        return projects;
    }

    private void fetchLokiLogs(
            EffectiveScope scope, String cluster, String query, String level, String traceId,
            int limit, List<Map<String, Object>> entries, List<String> notices
    ) {
        String base = grafanaBaseUrl.replaceAll("/+$", "");
        String basicAuth = buildBasicAuth(grafanaUser, grafanaPassword);
        try {
            String lokiDsUid = findGrafanaDatasourceUid(base, basicAuth, "loki");
            if (lokiDsUid == null || lokiDsUid.isBlank()) {
                notices.add("Loki datasource not found in Grafana.");
                return;
            }

            List<String> selectors = new ArrayList<>();
            String nsSelector = scope.promNamespaceMatcher();
            if (!nsSelector.isBlank()) {
                selectors.add(nsSelector);
            } else {
                selectors.add("namespace=~\".+\"");
            }
            if (!cluster.isBlank() && !"default-cluster".equalsIgnoreCase(cluster)) {
                selectors.add("cluster=\"" + escapePromLabel(cluster) + "\"");
            }
            StringBuilder logql = new StringBuilder("{").append(String.join(",", selectors)).append("}");
            if (!query.isBlank()) {
                logql.append(" |= `").append(query.replace("`", "")).append("`");
            }
            if (!traceId.isBlank()) {
                logql.append(" |= `").append(traceId.replace("`", "")).append("`");
            }
            if (!level.isBlank() && !"all".equalsIgnoreCase(level)) {
                logql.append(" |~ `(?i)").append(level.replace("`", "")).append("`");
            }

            long endNs = Instant.now().toEpochMilli() * 1_000_000L;
            long startNs = endNs - (3600L * 1_000_000_000L);
            String url = base + "/api/datasources/proxy/uid/" + lokiDsUid + "/loki/api/v1/query_range?query="
                    + URLEncoder.encode(logql.toString(), StandardCharsets.UTF_8)
                    + "&limit=" + limit + "&start=" + startNs + "&end=" + endNs + "&direction=BACKWARD";

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", basicAuth)
                    .timeout(Duration.ofSeconds(6))
                    .GET()
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                JsonNode results = objectMapper.readTree(res.body()).path("data").path("result");
                if (results.isArray()) {
                    for (JsonNode streamNode : results) {
                        JsonNode stream = streamNode.path("stream");
                        String ns = stream.path("namespace").asText("default");
                        String svc = stream.path("service_name").asText(stream.path("app").asText(stream.path("pod").asText("pod")));
                        String detectedLevel = stream.path("detected_level").asText(stream.path("level").asText("info"));
                        for (JsonNode val : streamNode.path("values")) {
                            if (!val.isArray() || val.size() < 2) continue;
                            long tsNs = Long.parseLong(val.get(0).asText("0"));
                            String line = val.get(1).asText("");
                            String extractedTrace = extractTraceId(line);
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("timestamp", Instant.ofEpochMilli(tsNs / 1_000_000L).toString());
                            item.put("level", inferLogLevel(detectedLevel, line));
                            item.put("service", svc);
                            item.put("namespace", ns);
                            item.put("traceId", extractedTrace);
                            item.put("message", line);
                            item.put("source", "loki");
                            entries.add(item);
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("Loki log fetch error: {}", ex.getMessage());
            notices.add("Loki query error: " + ex.getMessage());
        }
    }

    private void fetchOpenSearchLogs(
            EffectiveScope scope, String cluster, String query, String level, String traceId,
            int limit, List<Map<String, Object>> entries, List<String> notices
    ) {
        String grafanaBase = grafanaBaseUrl.replaceAll("/+$", "");
        String basicAuth = buildBasicAuth(grafanaUser, grafanaPassword);
        try {
            String osUid = findGrafanaDatasourceUid(grafanaBase, basicAuth, "opensearch");
            if (osUid == null || osUid.isBlank()) {
                notices.add("OpenSearch datasource not found in Grafana.");
                return;
            }

            List<Map<String, Object>> must = new ArrayList<>();
            if (!scope.admin()) {
                if (!scope.requestedNamespace().isBlank() && scope.isNamespaceAllowed(scope.requestedNamespace())) {
                    must.add(Map.of("match", Map.of("attributes.namespace", scope.requestedNamespace())));
                } else if (!scope.allowedNamespaces().isEmpty()) {
                    must.add(Map.of("terms", Map.of("attributes.namespace.keyword", new ArrayList<>(scope.allowedNamespaces()))));
                } else if (!scope.namespaceRegex().isBlank()) {
                    must.add(Map.of("regexp", Map.of("attributes.namespace.keyword", scope.namespaceRegex())));
                } else {
                    return;
                }
            } else if (!scope.requestedNamespace().isBlank()) {
                must.add(Map.of("match", Map.of("attributes.namespace", scope.requestedNamespace())));
            }
            if (!cluster.isBlank() && !"default-cluster".equalsIgnoreCase(cluster)) {
                must.add(Map.of("match", Map.of("attributes.cluster", cluster)));
            }
            if (!query.isBlank()) {
                must.add(Map.of("query_string", Map.of("query", "*" + query + "*")));
            }
            if (!traceId.isBlank()) {
                must.add(Map.of("query_string", Map.of("query", traceId)));
            }
            if (!level.isBlank() && !"all".equalsIgnoreCase(level)) {
                must.add(Map.of("query_string", Map.of("query", "*" + level + "*")));
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("size", Math.min(limit, 50));
            body.put("sort", List.of(Map.of("@timestamp", Map.of("order", "desc"))));
            if (!must.isEmpty()) {
                body.put("query", Map.of("bool", Map.of("must", must)));
            }

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(grafanaBase + "/api/datasources/proxy/uid/" + osUid + "/otel-logs/_search"))
                    .header("Authorization", basicAuth)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(6))
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                JsonNode hits = objectMapper.readTree(res.body()).path("hits").path("hits");
                if (hits.isArray()) {
                    for (JsonNode hit : hits) {
                        JsonNode src = hit.path("_source");
                        JsonNode attrs = src.path("attributes");
                        String msg = src.path("body").asText(src.path("message").asText(src.toString()));
                        String svc = attrs.path("container").asText(
                                attrs.path("pod").asText(src.path("service").asText("audit"))
                        );
                        String ns = attrs.path("namespace").asText(scope.requestedNamespace().isBlank() ? "system" : scope.requestedNamespace());
                        if (!scope.isNamespaceAllowed(ns)) continue;
                        String severityHint = src.path("severityText").asText(attrs.path("log_stream").asText("warn"));

                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("timestamp", src.path("@timestamp").asText(Instant.now().toString()));
                        item.put("level", inferLogLevel(severityHint, msg));
                        item.put("service", svc);
                        item.put("namespace", ns);
                        item.put("traceId", src.path("traceId").asText(src.path("trace_id").asText(extractTraceId(msg))));
                        item.put("message", msg);
                        item.put("source", "opensearch");
                        entries.add(item);
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("OpenSearch log fetch error: {}", ex.getMessage());
            notices.add("OpenSearch query error: " + ex.getMessage());
        }
    }

    private String findGrafanaDatasourceUid(String grafanaBase, String basicAuth, String keyword) throws Exception {
        HttpRequest dsReq = HttpRequest.newBuilder()
                .uri(URI.create(grafanaBase + "/api/datasources"))
                .header("Authorization", basicAuth)
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        HttpResponse<String> dsRes = httpClient.send(dsReq, HttpResponse.BodyHandlers.ofString());
        if (dsRes.statusCode() < 200 || dsRes.statusCode() >= 300) return null;

        JsonNode datasources = objectMapper.readTree(dsRes.body());
        if (datasources.isArray()) {
            for (JsonNode ds : datasources) {
                String type = ds.path("type").asText("").toLowerCase(Locale.ROOT);
                String name = ds.path("name").asText("").toLowerCase(Locale.ROOT);
                if (type.contains(keyword) || name.contains(keyword)) {
                    return ds.path("uid").asText(null);
                }
            }
        }
        return null;
    }

    private String buildBasicAuth(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private String escapePromLabel(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String inferLogLevel(String existing, String line) {
        String lower = (existing + " " + line).toLowerCase(Locale.ROOT);
        if (lower.contains("fatal") || lower.contains("error") || lower.contains("exception")) return "error";
        if (lower.contains("warn")) return "warn";
        if (lower.contains("debug")) return "debug";
        return "info";
    }

    private String extractTraceId(String line) {
        if (line == null || line.isBlank()) return "";
        int idx = line.toLowerCase(Locale.ROOT).indexOf("trace_id");
        if (idx < 0) idx = line.toLowerCase(Locale.ROOT).indexOf("traceid");
        if (idx >= 0) {
            String sub = line.substring(idx, Math.min(line.length(), idx + 48));
            String hex = sub.replaceAll(".*?([0-9a-fA-F]{16,32}).*", "$1");
            if (hex.matches("[0-9a-fA-F]{16,32}")) return hex;
        }
        return "";
    }

    private EffectiveScope resolveEffectiveScope(Authentication authentication, String requestedNamespace) {
        String cleanReqNs = requestedNamespace == null ? "" : requestedNamespace.trim();
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return new EffectiveScope(true, Set.of(), "", cleanReqNs);
        }

        String callerKey = TenantSecurityUtils.resolveCallerUsername(authentication);
        if (callerKey == null || callerKey.isBlank()) {
            return new EffectiveScope(false, Set.of(), "", cleanReqNs);
        }

        CachedTenantScope cached = tenantScopeCache.get(callerKey);
        Instant now = Instant.now();
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return new EffectiveScope(false, cached.namespaces(), cached.usernamePrefixRegex(), cleanReqNs);
        }

        Set<String> allowedNamespaces = new LinkedHashSet<>();
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            String token = jwt.getTokenValue();
            if (token != null && !token.isBlank()) {
                try {
                    String base = gatewayBaseUrl.replaceAll("/+$", "");
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create(base + "/api/v1/workspaces"))
                            .header("Authorization", "Bearer " + token)
                            .header("Accept", "application/json")
                            .timeout(Duration.ofSeconds(3))
                            .GET()
                            .build();
                    HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                    if (res.statusCode() >= 200 && res.statusCode() < 300) {
                        JsonNode root = objectMapper.readTree(res.body());
                        JsonNode items = root.isArray() ? root : (root.has("data") ? root.get("data") : root.path("content"));
                        if (items != null && items.isArray()) {
                            for (JsonNode ws : items) {
                                String ns = ws.path("namespace").asText(ws.path("k8sNamespace").asText(ws.path("slug").asText("")));
                                if (!ns.isBlank()) allowedNamespaces.add(ns.trim());
                            }
                        }
                    }
                } catch (Exception ex) {
                    log.debug("Workspace lookup for tenant {} fell back to username prefix: {}", callerKey, ex.getMessage());
                }
            }
        }

        String sanitized = callerKey.toLowerCase(Locale.ROOT)
                .replaceAll("@.*$", "")
                .replaceAll("[^a-z0-9-]", "");
        String prefixRegex = sanitized.isBlank() ? "" : "ws-" + sanitized + "(-.*)?";
        tenantScopeCache.put(callerKey, new CachedTenantScope(allowedNamespaces, prefixRegex, now.plusSeconds(60)));
        return new EffectiveScope(false, allowedNamespaces, prefixRegex, cleanReqNs);
    }

    private double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}

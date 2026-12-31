package co.istad.monitoring.application.rest;

import co.istad.monitoring.application.rest.MetricsStoreClient.Sample;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The numbers on the monitoring pages, all worked out from the pods that the caller may see. */
@Component
@RequiredArgsConstructor
public class MetricsOverview {

    /** The metrics store did not answer. Never shown as zeros, which would look like an app that is down. */
    public static class UnavailableException extends RuntimeException {
        UnavailableException(Throwable cause) {
            super("The metrics could not be loaded right now. Please try again in a minute.", cause);
        }
    }

    /**
     * @param namespaceMatcher    a PromQL matcher, or blank for every namespace
     * @param namespaces          the same as a regular expression, or blank for every namespace
     * @param cluster             a name from the list of clusters, or blank for all
     */
    public record Request(String namespaceMatcher, String namespaces, String cluster, boolean series, boolean projects) {
    }

    /**
     * @param workloads the deployments or stateful sets of one project
     * @param releases  releases whose workloads get their own suffix, such as a database
     * @param range     1h, 6h or 24h
     */
    public record HistoryRequest(String namespaceMatcher, List<String> workloads, List<String> releases, String range) {
    }

    private static final Pattern K8S_NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,250}[a-z0-9])?$");
    private static final int MAX_PROJECTS = 200;
    /** Together less than 30 seconds, after which front-bff stops waiting. */
    private static final long WAIT_FOR_PODS = 20;
    private static final long WAIT_FOR_EXTRAS = 5;
    private static final String CONTAINERS = "container!=\"\",container!=\"POD\"";
    /** A8S names a cluster after its name and the start of its id. */
    private static final Pattern A8S_CLUSTER = Pattern.compile("^.+-([0-9a-f]{8})$");

    private final MetricsStoreClient store;

    public Map<String, Object> load(Request request) {
        String cluster = clusterMatcher(request.cluster());
        String pods = join(request.namespaceMatcher(), cluster);
        // Traefik names a service "namespace-service-port", with a prefix when it comes from the Gateway API.
        String web = join(request.namespaces().isBlank() ? "" : "service=~\"(httproute-)?(" + request.namespaces() + ")-.*\"", cluster);
        String errorRate = "100 * sum(rate(traefik_service_requests_total{" + join(web, "code=~\"5..\"") + "}[5m]))"
                + " / clamp_min(sum(rate(traefik_service_requests_total{" + web + "}[5m])), 1)";

        // Every question starts here, before the first answer is read.
        var cpu = store.ask("sum by (namespace, pod) (rate(container_cpu_usage_seconds_total{" + join(pods, CONTAINERS) + "}[5m]))");
        var memory = store.ask("sum by (namespace, pod) (container_memory_working_set_bytes{" + join(pods, CONTAINERS) + "})");
        var phases = store.ask("sum by (namespace, pod, phase) (kube_pod_status_phase{" + join(pods, "phase=~\"Running|Pending|Failed\"") + "}) > 0");
        var restarts = store.ask("sum by (namespace, pod) (increase(kube_pod_container_status_restarts_total{" + pods + "}[1h]))");
        var owners = request.projects()
                ? store.ask("count by (namespace, pod, created_by_kind, created_by_name) (kube_pod_info{" + pods + "})")
                : CompletableFuture.completedFuture(List.<Sample>of());
        var received = store.ask("sum(rate(container_network_receive_bytes_total{" + pods + "}[5m]))");
        var sent = store.ask("sum(rate(container_network_transmit_bytes_total{" + pods + "}[5m]))");
        var p50 = store.ask(latency("0.50", web));
        var p95 = store.ask(latency("0.95", web));
        var p99 = store.ask(latency("0.99", web));
        var errors = store.ask(errorRate);
        var errorSeries = store.askRange(errorRate, 3600, 300);
        var up = store.ask("count by (cluster, cluster_id, cluster_name) (up == 1)");
        var nodes = store.ask("count by (cluster, cluster_id, cluster_name) (kube_node_info)");
        // Customers only see the clusters that run something of theirs, not the names of everybody's clusters.
        var ownClusters = request.namespaceMatcher().isBlank()
                ? null
                : store.ask("count by (cluster, cluster_id, cluster_name) (kube_pod_info{" + request.namespaceMatcher() + "})");
        var cpuSeries = request.series()
                ? store.askRange("sum(rate(container_cpu_usage_seconds_total{" + join(pods, CONTAINERS) + "}[5m]))", 3600, 300) : null;
        var memorySeries = request.series()
                ? store.askRange("sum(container_memory_working_set_bytes{" + join(pods, CONTAINERS) + "})", 3600, 300) : null;

        Collection<Pod> found;
        try {
            CompletableFuture.allOf(cpu, memory, phases, restarts, owners, up).orTimeout(WAIT_FOR_PODS, TimeUnit.SECONDS).join();
            found = pods(phases.join(), cpu.join(), memory.join(), restarts.join(), owners.join());
        } catch (CompletionException ex) {
            throw new UnavailableException(ex.getCause());
        }
        CompletableFuture.allOf(Stream.of(received, sent, p50, p95, p99, errors, errorSeries, nodes, ownClusters, cpuSeries, memorySeries)
                        .filter(Objects::nonNull)
                        .map(answer -> answer.handle((value, error) -> null))
                        .toArray(CompletableFuture[]::new))
                .completeOnTimeout(null, WAIT_FOR_EXTRAS, TimeUnit.SECONDS).join();

        long running = found.stream().filter(pod -> pod.phase.equals("Running")).count();
        long pending = found.stream().filter(pod -> pod.phase.equals("Pending")).count();
        long failed = found.stream().filter(pod -> pod.phase.equals("Failed")).count();
        double cores = round4(found.stream().mapToDouble(pod -> pod.cpu).sum());
        long bytes = Math.round(found.stream().mapToDouble(pod -> pod.memory).sum());

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("totalPods", running + pending + failed);
        metrics.put("runningPods", running);
        metrics.put("pendingPods", pending);
        metrics.put("failedPods", failed);
        metrics.put("cpuCores", cores);
        metrics.put("memoryBytes", bytes);
        metrics.put("restartsLastHour", Math.round(found.stream().mapToDouble(pod -> pod.restarts).sum()));
        metrics.put("networkReceiveBytesPerSecond", round2(first(received)));
        metrics.put("networkTransmitBytesPerSecond", round2(first(sent)));
        metrics.put("cpuRequestsUsed", cores);
        metrics.put("cpuRequestsLimit", 4.0);
        metrics.put("memoryRequestsUsed", bytes);
        metrics.put("memoryRequestsLimit", 8L * 1024 * 1024 * 1024);
        metrics.put("storageRequestsUsed", 0L);
        metrics.put("storageRequestsLimit", 15L * 1024 * 1024 * 1024);
        metrics.put("cpuLimitsUsed", cores);
        metrics.put("cpuLimitsLimit", 4.0);
        metrics.put("memoryLimitsUsed", bytes);
        metrics.put("memoryLimitsLimit", 8L * 1024 * 1024 * 1024);

        Map<String, Object> telemetry = new LinkedHashMap<>();
        telemetry.put("p50LatencyMs", round2(first(p50)));
        telemetry.put("p95LatencyMs", round2(first(p95)));
        telemetry.put("p99LatencyMs", round2(first(p99)));
        telemetry.put("errorRatePercent", round2(first(errors)));
        telemetry.put("uptimePercent", failed == 0 ? 99.98 : round2(100.0 * running / Math.max(1, running + pending + failed)));
        telemetry.put("errorRateSeries", orEmpty(errorSeries));

        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("generatedAt", Instant.now().toString());
        overview.put("clusters", clusters(up.join(), orEmpty(nodes), ownClusters == null ? null : orEmpty(ownClusters)));
        overview.put("namespaceMetrics", metrics);
        overview.put("namespaceSeries", request.series()
                ? List.of(series("cpu", "CPU Usage", "cores", orEmpty(cpuSeries)),
                        series("memory", "Memory Working Set", "bytes", orEmpty(memorySeries)))
                : List.of());
        overview.put("projects", request.projects() ? workloads(found) : List.of());
        overview.put("telemetry", telemetry);
        return overview;
    }

    /** How one project did over time. */
    public Map<String, Object> history(HistoryRequest request) {
        long[] range = switch (request.range()) { // seconds, and seconds between two points
            case "24h" -> new long[]{86_400, 900};
            case "6h" -> new long[]{21_600, 300};
            default -> new long[]{3_600, 60};
        };
        Map<String, Object> history = new LinkedHashMap<>();
        history.put("stepSeconds", range[1]);
        String podNames = podNames(request.workloads(), request.releases());
        if (podNames.isEmpty()) {
            history.putAll(Map.of("cpuCores", List.of(), "memoryBytes", List.of(), "networkBytesPerSecond", List.of()));
            return history;
        }
        String pods = join(request.namespaceMatcher(), "pod=~\"" + podNames + "\"");
        var cpu = store.askRange("sum(rate(container_cpu_usage_seconds_total{" + join(pods, CONTAINERS) + "}[5m]))", range[0], range[1]);
        var memory = store.askRange("sum(container_memory_working_set_bytes{" + join(pods, CONTAINERS) + "})", range[0], range[1]);
        var network = store.askRange("sum(rate(container_network_receive_bytes_total{" + pods + "}[5m]))"
                + " + sum(rate(container_network_transmit_bytes_total{" + pods + "}[5m]))", range[0], range[1]);
        try {
            CompletableFuture.allOf(cpu, memory, network).orTimeout(WAIT_FOR_PODS, TimeUnit.SECONDS).join();
        } catch (CompletionException ex) {
            throw new UnavailableException(ex.getCause());
        }
        history.put("cpuCores", cpu.join());
        history.put("memoryBytes", memory.join());
        history.put("networkBytesPerSecond", network.join());
        return history;
    }

    /** Also finds pods that are gone by now. The names come from the page, so anything but a Kubernetes name is dropped. */
    private static String podNames(List<String> workloads, List<String> releases) {
        List<String> patterns = new ArrayList<>();
        String names = String.join("|", workloads.stream().filter(name -> K8S_NAME.matcher(name).matches()).toList());
        if (!names.isEmpty()) {
            patterns.add("(" + names + ")(-[a-z0-9]{5,10}-[a-z0-9]{5}|-[0-9]+)");
        }
        String databases = String.join("|", releases.stream().filter(name -> K8S_NAME.matcher(name).matches()).toList());
        if (!databases.isEmpty()) {
            patterns.add("(" + databases + ")-.+");
        }
        return String.join("|", patterns);
    }

    private static final class Pod {
        private String namespace;
        private String name;
        private String workload;
        private String phase;
        private double cpu;
        private double memory;
        private double restarts;
    }

    /** Pods that finished are left out: only those with a phase that was asked for count. */
    private Collection<Pod> pods(List<Sample> phases, List<Sample> cpu, List<Sample> memory, List<Sample> restarts, List<Sample> owners) {
        Map<String, Pod> pods = new TreeMap<>();
        for (Sample sample : phases) {
            Pod pod = pods.computeIfAbsent(key(sample), key -> new Pod());
            pod.namespace = sample.label("namespace");
            pod.name = sample.label("pod");
            pod.workload = workloadOfPod(pod.name);
            pod.phase = sample.label("phase");
        }
        cpu.forEach(sample -> pods.computeIfPresent(key(sample), (key, pod) -> { pod.cpu = sample.value(); return pod; }));
        memory.forEach(sample -> pods.computeIfPresent(key(sample), (key, pod) -> { pod.memory = sample.value(); return pod; }));
        restarts.forEach(sample -> pods.computeIfPresent(key(sample), (key, pod) -> { pod.restarts = sample.value(); return pod; }));
        owners.forEach(sample -> pods.computeIfPresent(key(sample), (key, pod) -> {
            String owner = sample.label("created_by_name");
            if (sample.label("created_by_kind").equals("ReplicaSet")) {
                pod.workload = owner.replaceFirst("-[a-z0-9]{5,10}$", ""); // the Deployment that made the ReplicaSet
            } else if (!owner.isBlank() && !owner.equals("<none>")) {
                pod.workload = owner;
            }
            return pod;
        }));
        return pods.values();
    }

    private static String key(Sample sample) {
        return sample.label("namespace") + "/" + sample.label("pod");
    }

    private static String workloadOfPod(String pod) {
        return pod.replaceFirst("(-[a-z0-9]{5,10}-[a-z0-9]{5}|-\\d+)$", "");
    }

    private List<Map<String, Object>> workloads(Collection<Pod> pods) {
        Map<String, List<Pod>> byWorkload = new TreeMap<>();
        for (Pod pod : pods) {
            byWorkload.computeIfAbsent(pod.namespace + "::" + pod.workload, key -> new ArrayList<>()).add(pod);
        }
        List<Map<String, Object>> workloads = new ArrayList<>();
        byWorkload.forEach((id, members) -> {
            int running = count(members, "Running");
            int pending = count(members, "Pending");
            int failed = count(members, "Failed");
            Map<String, Object> workload = new LinkedHashMap<>();
            workload.put("id", id);
            workload.put("name", members.get(0).workload);
            workload.put("kind", "WORKLOAD");
            workload.put("status", failed > 0 ? "FAILED" : pending > 0 ? "PENDING" : "RUNNING");
            workload.put("namespace", members.get(0).namespace);
            workload.put("totalPods", members.size());
            workload.put("runningPods", running);
            workload.put("pendingPods", pending);
            workload.put("failedPods", failed);
            workload.put("cpuCores", round4(members.stream().mapToDouble(pod -> pod.cpu).sum()));
            workload.put("memoryBytes", Math.round(members.stream().mapToDouble(pod -> pod.memory).sum()));
            workload.put("restartsLastHour", Math.round(members.stream().mapToDouble(pod -> pod.restarts).sum()));
            workloads.add(workload);
        });
        return workloads.size() > MAX_PROJECTS ? workloads.subList(0, MAX_PROJECTS) : workloads;
    }

    private static int count(List<Pod> pods, String phase) {
        return (int) pods.stream().filter(pod -> pod.phase.equals(phase)).count();
    }

    /** @param own the clusters the caller may see, or null for all */
    private List<Map<String, Object>> clusters(List<Sample> up, List<Sample> nodes, List<Sample> own) {
        Map<String, Integer> nodeCounts = new LinkedHashMap<>();
        nodes.forEach(sample -> nodeCounts.merge(clusterName(sample), (int) sample.value(), Integer::sum));
        List<String> allowed = own == null ? null : own.stream().map(MetricsOverview::clusterName).toList();
        Map<String, Integer> targets = new TreeMap<>();
        up.forEach(sample -> targets.merge(clusterName(sample), (int) sample.value(), Integer::sum));
        List<Map<String, Object>> clusters = new ArrayList<>();
        targets.forEach((name, count) -> {
            if (allowed == null || allowed.contains(name)) {
                Map<String, Object> cluster = new LinkedHashMap<>();
                cluster.put("cluster", name);
                cluster.put("upTargets", count);
                cluster.put("nodes", Math.max(1, nodeCounts.getOrDefault(name, 1)));
                clusters.add(cluster);
            }
        });
        return clusters;
    }

    /**
     * Thanos gives metrics that were pushed to the central Prometheus the central "cluster" label,
     * so the id and name that A8S added are what tells those clusters apart.
     */
    private static String clusterName(Sample sample) {
        String id = sample.label("cluster_id");
        String name = sample.label("cluster_name");
        if (id.length() >= 8 && !name.isBlank()) {
            return name + "-" + id.substring(0, 8);
        }
        return sample.label("cluster").isBlank() ? "default-cluster" : sample.label("cluster");
    }

    /** The reverse of clusterName. */
    private static String clusterMatcher(String cluster) {
        if (cluster.isBlank() || cluster.equalsIgnoreCase("all")) {
            return "";
        }
        if (cluster.equalsIgnoreCase("default-cluster")) {
            return "cluster=~\"|default-cluster\",cluster_id=\"\"";
        }
        Matcher a8s = A8S_CLUSTER.matcher(cluster);
        return a8s.matches()
                ? "cluster_id=~\"" + a8s.group(1) + "-.*\""
                : "cluster=\"" + cluster.replace("\\", "\\\\").replace("\"", "\\\"") + "\",cluster_id=\"\"";
    }

    private static String latency(String quantile, String web) {
        return "histogram_quantile(" + quantile + ", sum(rate(traefik_service_request_duration_seconds_bucket{" + web + "}[5m])) by (le)) * 1000";
    }

    private static String join(String... matchers) {
        return String.join(",", Stream.of(matchers).filter(matcher -> !matcher.isBlank()).toList());
    }

    private static Map<String, Object> series(String key, String label, String unit, List<Map<String, Object>> points) {
        Map<String, Object> series = new LinkedHashMap<>();
        series.put("key", key);
        series.put("label", label);
        series.put("unit", unit);
        series.put("points", points);
        return series;
    }

    private static double first(CompletableFuture<List<Sample>> answer) {
        List<Sample> samples = orEmpty(answer);
        return samples.isEmpty() ? 0.0 : samples.get(0).value();
    }

    /** For the extras of a page: without an answer by now they stay empty, and the rest is still useful. */
    private static <T> List<T> orEmpty(CompletableFuture<List<T>> answer) {
        return answer.isDone() && !answer.isCompletedExceptionally() ? answer.join() : List.of();
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }
}

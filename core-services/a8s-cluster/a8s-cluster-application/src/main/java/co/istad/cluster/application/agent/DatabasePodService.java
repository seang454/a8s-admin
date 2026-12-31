package co.istad.cluster.application.agent;

import co.istad.cluster.service.port.output.AgentProxyPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Looks after the database pods of one namespace on a connected cluster. It never touches a pod that is no database. */
@Service
@RequiredArgsConstructor
public class DatabasePodService {

    /** What the charts and the database operators put on their pods, and nobody else. */
    private static final Set<String> CHARTS = Set.of("a8s-postgresql", "a8s-mysql", "a8s-mongodb", "a8s-redis",
            "a8s-cassandra", "a8s-sqlserver", "a8s-oracle");
    private static final Set<String> OPERATORS = Set.of("percona-xtradb-cluster-operator", "percona-server-mongodb-operator");
    private static final Set<String> OPERATOR_LABELS =
            Set.of("cnpg.io/cluster", "cassandra.datastax.com/cluster", "redis_setup_type");
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(25);

    private final AgentSessionRegistry agents;
    private final PodCommandRunner commands;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Empty when the namespace has no such pod or it is no database. */
    public boolean isDatabase(UUID clusterId, String namespace, String pod) {
        JsonNode found = get(clusterId, "/api/v1/namespaces/" + namespace + "/pods/" + pod);
        return found != null && isDatabase(found);
    }

    private static boolean isDatabase(JsonNode pod) {
        JsonNode labels = pod.path("metadata").path("labels");
        return CHARTS.contains(labels.path("app.kubernetes.io/name").asText())
                || OPERATORS.contains(labels.path("app.kubernetes.io/managed-by").asText())
                || OPERATOR_LABELS.stream().anyMatch(labels::has);
    }

    public PodCommandRunner.Result run(UUID clusterId, String namespace, String pod, String container, String script) {
        return commands.run(clusterId, namespace, pod, container, script, COMMAND_TIMEOUT);
    }

    /** The last lines of the database itself, each after its time; null when the cluster has none. */
    public String logs(UUID clusterId, String namespace, String pod, int lines) {
        String path = "/api/v1/namespaces/" + namespace + "/pods/" + pod;
        JsonNode found = get(clusterId, path);
        if (found == null) {
            return null;
        }
        AgentProxyPort.K8sApiResponse response = agents.sendApiRequest(clusterId, "GET", path + "/log?timestamps=true&tailLines=" + lines
                + "&container=" + found.path("spec").path("containers").path(0).path("name").asText(), null, null);
        return response.statusCode() == 200 ? response.body() : null;
    }

    /** Kubernetes starts a new pod with the same disk. */
    public boolean restart(UUID clusterId, String namespace, String pod) {
        int status = agents.sendApiRequest(
                clusterId, "DELETE", "/api/v1/namespaces/" + namespace + "/pods/" + pod, null, "application/json").statusCode();
        return status >= 200 && status < 300;
    }

    /** @param reachable whether the cluster answered; without that nobody knows of its disks */
    public record Disks(boolean reachable, List<String> names) {}

    /** @param engine only for a database cluster; the operator puts it into the names */
    public Disks findDisks(UUID clusterId, String namespace, String release, String engine) {
        List<JsonNode> found = disksOf(clusterId, namespace, release, engine);
        return found == null ? new Disks(false, List.of()) : new Disks(true, namesOf(found));
    }

    /**
     * Deletes the disks of a deleted database. Kubernetes waits with each until no server uses it any more, so this can be
     * asked for while they still stop.
     */
    public Disks deleteDisks(UUID clusterId, String namespace, String release, String engine) {
        List<JsonNode> found = disksOf(clusterId, namespace, release, engine);
        if (found == null) {
            return new Disks(false, List.of());
        }
        String database = engine == null ? null : release + "-" + engine.toLowerCase(Locale.ROOT);
        if ("CASSANDRA".equalsIgnoreCase(engine)) {
            cleanupCassandraResources(clusterId, namespace, database);
        }
        if (!found.isEmpty() && database != null) {
            leaveWith(found.getFirst(), clusterId, namespace, database);
        }
        boolean all = true;
        for (String name : namesOf(found)) {
            int status = agents.sendApiRequest(clusterId, "DELETE", disks(namespace) + "/" + name, null, "application/json").statusCode();
            all &= status >= 200 && status < 300 || status == 404;
        }
        return new Disks(all, namesOf(found));
    }

    /**
     * K8ssandra leaves CassandraDatacenter, its StatefulSet/pods, and TLS secrets behind when K8ssandraCluster is
     * deleted, which otherwise keeps the PVCs stuck in Terminating forever.
     */
    private void cleanupCassandraResources(UUID clusterId, String namespace, String database) {
        String dcBase = "/apis/cassandra.datastax.com/v1beta1/namespaces/" + namespace + "/cassandradatacenters";
        JsonNode dcs = get(clusterId, dcBase);
        if (dcs != null) {
            for (JsonNode dc : dcs.path("items")) {
                String dcName = dc.path("metadata").path("name").asText();
                String clusterName = dc.path("spec").path("clusterName").asText();
                String k8ssLabel = dc.path("metadata").path("labels").path("k8ssandra.io/cluster-name").asText();
                if (!dcName.isEmpty() && (database.equals(clusterName) || database.equals(k8ssLabel))) {
                    agents.sendApiRequest(clusterId, "DELETE", dcBase + "/" + dcName, null, "application/json");
                }
            }
        }

        String stsBase = "/apis/apps/v1/namespaces/" + namespace + "/statefulsets";
        JsonNode stsList = get(clusterId, stsBase);
        if (stsList != null) {
            for (JsonNode sts : stsList.path("items")) {
                String stsName = sts.path("metadata").path("name").asText();
                JsonNode labels = sts.path("metadata").path("labels");
                if (!stsName.isEmpty() && (database.equals(labels.path("cassandra.datastax.com/cluster").asText())
                        || database.equals(labels.path("app.kubernetes.io/instance").asText()))) {
                    agents.sendApiRequest(clusterId, "DELETE", stsBase + "/" + stsName, null, "application/json");
                }
            }
        }

        for (String secretName : List.of(
                database + "-public-tls",
                database + "-credentials",
                "cassandra-server-keystore-secret",
                "cassandra-client-trust-secret"
        )) {
            String path = "/api/v1/namespaces/" + namespace + "/secrets/" + secretName;
            if (get(clusterId, path) != null) {
                agents.sendApiRequest(clusterId, "DELETE", path, null, "application/json");
            }
        }

        String caPath = "/api/v1/namespaces/" + namespace + "/configmaps/" + database + "-client-ca";
        if (get(clusterId, caPath) != null) {
            agents.sendApiRequest(clusterId, "DELETE", caPath, null, "application/json");
        }
    }

    /**
     * The Percona operators keep their own passwords and key for a database of the same name, which would not fit a new one.
     * Deleted now, the operator would only write them again, so they go when the disk is gone.
     */
    private void leaveWith(JsonNode disk, UUID clusterId, String namespace, String database) {
        Map<String, Object> owner = Map.of("apiVersion", "v1", "kind", "PersistentVolumeClaim",
                "name", disk.path("metadata").path("name").asText(), "uid", disk.path("metadata").path("uid").asText());
        String patch = objectMapper.valueToTree(Map.of("metadata", Map.of("ownerReferences", List.of(owner)))).toString();
        for (String name : List.of("internal-" + database, "internal-" + database + "-users", database + "-mongodb-encryption-key")) {
            String path = "/api/v1/namespaces/" + namespace + "/secrets/" + name;
            JsonNode secret = get(clusterId, path);
            if (secret != null && secret.path("metadata").path("ownerReferences").isEmpty()) {
                agents.sendApiRequest(clusterId, "PATCH", path, patch, "application/merge-patch+json");
            }
        }
    }

    private List<JsonNode> disksOf(UUID clusterId, String namespace, String release, String engine) {
        JsonNode list = get(clusterId, disks(namespace));
        if (list == null) {
            return null;
        }
        List<JsonNode> found = new ArrayList<>();
        list.path("items").forEach(disk -> {
            if (isDiskOf(disk.path("metadata").path("labels"), release, engine)) {
                found.add(disk);
            }
        });
        return found;
    }

    /** Only what the charts and operators write themselves, and the whole name: "shop" has nothing to do with "shop-2". */
    private static boolean isDiskOf(JsonNode labels, String release, String engine) {
        String instance = labels.path("app.kubernetes.io/instance").asText();
        if (engine == null) {
            return CHARTS.contains(labels.path("app.kubernetes.io/name").asText()) && instance.equals(release);
        }
        String database = release + "-" + engine.toLowerCase(Locale.ROOT);
        String app = labels.path("app").asText();
        return OPERATORS.contains(labels.path("app.kubernetes.io/managed-by").asText()) && instance.equals(database)
                || labels.path("cnpg.io/cluster").asText().equals(database)
                || labels.path("cassandra.datastax.com/cluster").asText().equals(database)
                || labels.has("redis_setup_type") && (app.equals(database + "-leader") || app.equals(database + "-follower"));
    }

    private static List<String> namesOf(List<JsonNode> disks) {
        return disks.stream().map(disk -> disk.path("metadata").path("name").asText()).toList();
    }

    private static String disks(String namespace) {
        return "/api/v1/namespaces/" + namespace + "/persistentvolumeclaims";
    }

    /**
     * Size and use of the databases in a namespace. A use is null when the cluster does not measure it, so that nobody
     * mistakes "unknown" for "nothing".
     */
    public Map<String, Object> usage(UUID clusterId, String namespace) {
        String base = "/api/v1/namespaces/" + namespace;
        JsonNode list = get(clusterId, base + "/pods");
        if (list == null) {
            return Map.of("reachable", false, "pods", List.of());
        }
        Map<String, double[]> used = new HashMap<>();
        JsonNode metrics = get(clusterId, "/apis/metrics.k8s.io/v1beta1/namespaces/" + namespace + "/pods");
        if (metrics != null) {
            for (JsonNode item : metrics.path("items")) {
                double cpu = 0;
                long memory = 0;
                for (JsonNode container : item.path("containers")) {
                    cpu += ClusterHealthAgentService.parseCpuCores(container.path("usage").path("cpu").asText("0"));
                    memory += ClusterHealthAgentService.parseMemoryBytes(container.path("usage").path("memory").asText("0"));
                }
                used.put(item.path("metadata").path("name").asText(), new double[]{cpu, memory});
            }
        }

        List<JsonNode> databases = new ArrayList<>();
        Set<String> nodes = new TreeSet<>();
        for (JsonNode pod : list.path("items")) {
            if (isDatabase(pod)) {
                databases.add(pod);
                String node = pod.path("spec").path("nodeName").asText();
                if (!node.isEmpty()) {
                    nodes.add(node);
                }
            }
        }
        Map<String, long[]> disks = new HashMap<>();
        for (String node : nodes) {
            JsonNode stats = get(clusterId, "/api/v1/nodes/" + node + "/proxy/stats/summary");
            if (stats != null) {
                readDisks(stats, namespace, disks);
            }
        }
        return Map.of("reachable", true, "pods", databases.stream().map(pod -> describe(pod, used, disks)).toList());
    }

    /** The largest disk of each pod is the one with the data. */
    private static void readDisks(JsonNode stats, String namespace, Map<String, long[]> disks) {
        for (JsonNode pod : stats.path("pods")) {
            if (!namespace.equals(pod.path("podRef").path("namespace").asText())) {
                continue;
            }
            for (JsonNode volume : pod.path("volume")) {
                long size = volume.path("capacityBytes").asLong();
                if (volume.has("pvcRef") && size > 0) {
                    disks.merge(pod.path("podRef").path("name").asText(),
                            new long[]{volume.path("usedBytes").asLong(), size}, (a, b) -> a[1] >= b[1] ? a : b);
                }
            }
        }
    }

    private Map<String, Object> describe(JsonNode pod, Map<String, double[]> used, Map<String, long[]> disks) {
        String name = pod.path("metadata").path("name").asText();
        JsonNode status = pod.path("status");
        boolean ready = !status.path("containerStatuses").isEmpty() && pod.path("metadata").path("deletionTimestamp").isMissingNode();
        int restarts = 0;
        for (JsonNode container : status.path("containerStatuses")) {
            restarts += container.path("restartCount").asInt();
            ready &= container.path("ready").asBoolean();
        }
        double cpu = 0;
        long memory = 0;
        for (JsonNode container : pod.path("spec").path("containers")) {
            JsonNode limits = container.path("resources").path("limits");
            cpu += ClusterHealthAgentService.parseCpuCores(limits.path("cpu").asText("0"));
            memory += ClusterHealthAgentService.parseMemoryBytes(limits.path("memory").asText("0"));
        }
        double[] use = used.get(name);
        long[] disk = disks.get(name);

        Map<String, Object> shown = new LinkedHashMap<>();
        shown.put("name", name);
        shown.put("labels", objectMapper.convertValue(pod.path("metadata").path("labels"), Map.class));
        shown.put("creationTimestamp", pod.path("metadata").path("creationTimestamp").asText());
        shown.put("status", status.path("phase").asText("Unknown"));
        shown.put("ready", ready);
        shown.put("restarts", restarts);
        shown.put("cpuUsed", use == null ? null : use[0]);
        shown.put("cpuLimit", cpu == 0 ? null : cpu);
        shown.put("memoryUsed", use == null ? null : (long) use[1]);
        shown.put("memoryLimit", memory == 0 ? null : memory);
        shown.put("diskUsed", disk == null ? null : disk[0]);
        shown.put("diskSize", disk == null ? null : disk[1]);
        return shown;
    }

    private JsonNode get(UUID clusterId, String path) {
        if (!agents.isConnected(clusterId)) {
            return null;
        }
        AgentProxyPort.K8sApiResponse response = agents.sendApiRequest(clusterId, "GET", path, null, "application/json");
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return null;
        }
        try {
            return objectMapper.readTree(response.body());
        } catch (IOException ex) {
            return null;
        }
    }
}

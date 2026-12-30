package co.istad.dbaas.application.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** What the cluster says about a single database. That its files were saved does not mean that it runs. */
@Service
@Slf4j
public class DatabaseRuntimeService {

    /** PROVISIONING: not running yet. UNKNOWN: the cluster could not be asked. */
    public enum State { RUNNING, PROVISIONING, FAILED, UNKNOWN }

    /** @param reason as Kubernetes names it; empty when there is nothing to explain */
    public record Runtime(State state, String message, String reason) {}

    public record ClusterRuntime(Runtime runtime, int readyServers, int servers) {}

    private static final Set<String> BROKEN = Set.of("CrashLoopBackOff", "Error", "OOMKilled", "ContainerCannotRun", "RunContainerError",
            "ImagePullBackOff", "ErrImagePull", "InvalidImageName", "CreateContainerConfigError", "CreateContainerError", "PostStartHookError");
    private static final Runtime RUNNING = new Runtime(State.RUNNING, "The database is running.", "");
    private static final Runtime STARTING = new Runtime(State.PROVISIONING, "The database is starting.", "");
    private static final Runtime UNREACHABLE = new Runtime(State.UNKNOWN,
            "The cluster cannot be reached right now, so A8S does not know whether the database runs.", "");

    /** A new disk and image take a few minutes, during which it is normal that nothing runs. */
    private static final Duration PATIENCE = Duration.ofMinutes(10);
    private static final int PUBLIC_CHECK_TIMEOUT_MS = 3_000;

    private final RestTemplate restTemplate;

    @Value("${cluster.service-url:http://localhost:20260}")
    private String clusterServiceUrl = "http://localhost:20260";

    public DatabaseRuntimeService() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(8_000);
        restTemplate = new RestTemplate(factory);
    }

    /** All pods of a namespace on one cluster; null when the cluster could not be asked. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> fetchPods(String namespace, String targetClusterName, String authHeader) {
        try {
            URI uri = UriComponentsBuilder.fromUriString(clusterServiceUrl.replaceAll("/+$", "") + "/api/v1/clusters/namespace-pods")
                    .queryParam("namespace", "{namespace}").queryParam("clusterId", "{clusterId}")
                    .encode().buildAndExpand(namespace, targetClusterName.replaceFirst("^cluster-", "")).toUri();
            HttpHeaders headers = new HttpHeaders();
            if (StringUtils.hasText(authHeader)) {
                headers.set(HttpHeaders.AUTHORIZATION, authHeader);
            }
            Map<String, Object> body = restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), Map.class).getBody();
            return body != null && Boolean.TRUE.equals(body.get("reachable")) && body.get("pods") instanceof List<?> pods
                    ? (List<Map<String, Object>>) pods : null;
        } catch (RuntimeException ex) {
            log.warn("Could not ask the cluster for the pods of {}: {}", namespace, ex.getMessage());
            return null;
        }
    }

    public Runtime read(Map<String, Object> database, List<Map<String, Object>> namespacePods, Instant now) {
        if (namespacePods == null) {
            return UNREACHABLE;
        }
        Map<String, Object> pod = findPod(database, namespacePods);
        return pod == null ? readMissing(database, now) : readPod(pod, now);
    }

    /** The newest pod of a single database, or null. */
    public Map<String, Object> findPod(Map<String, Object> database, List<Map<String, Object>> namespacePods) {
        return namespacePods.stream()
                .filter(candidate -> candidate.get("labels") instanceof Map<?, ?> labels
                        && Objects.equals(labels.get("app.kubernetes.io/instance"), database.get("releaseName"))
                        && Objects.equals(labels.get("app.kubernetes.io/name"), database.get("chartName")))
                .max(Comparator.comparing(candidate -> text(candidate.get("creationTimestamp"))))
                .orElse(null);
    }

    /** The servers of a database cluster, newest first, and what its operator started to set them up. */
    private static List<Map<String, Object>> clusterPods(Map<String, Object> cluster, List<Map<String, Object>> namespacePods) {
        String prefix = cluster.get("releaseName") + "-" + text(cluster.get("engine")).toLowerCase(Locale.ROOT) + "-";
        return namespacePods.stream()
                .filter(pod -> text(pod.get("name")).startsWith(prefix) && !"Succeeded".equals(pod.get("status")))
                .sorted(Comparator.comparing((Map<String, Object> pod) -> text(pod.get("creationTimestamp"))).reversed())
                .toList();
    }

    /** Setup and backup jobs are no servers. */
    private static boolean isServer(Map<String, Object> pod) {
        return !(pod.get("labels") instanceof Map<?, ?> labels
                && (labels.containsKey("job-name") || labels.containsKey("batch.kubernetes.io/job-name")));
    }

    public List<Map<String, Object>> findServers(Map<String, Object> cluster, List<Map<String, Object>> namespacePods) {
        return clusterPods(cluster, namespacePods).stream().filter(DatabaseRuntimeService::isServer)
                .sorted(Comparator.comparing(pod -> text(pod.get("name")))).toList();
    }

    /** The servers of a database cluster. Its operator names them after the release and the engine. */
    public ClusterRuntime readCluster(Map<String, Object> cluster, List<Map<String, Object>> namespacePods, Instant now) {
        int wanted = cluster.get("instances") instanceof Number instances ? instances.intValue() : 1;
        if (namespacePods == null) {
            return new ClusterRuntime(UNREACHABLE, 0, wanted);
        }
        // A setup job is no server, but can explain why there are none.
        List<Map<String, Object>> pods = clusterPods(cluster, namespacePods);
        List<Map<String, Object>> servers = pods.stream().filter(DatabaseRuntimeService::isServer).toList();
        int ready = (int) servers.stream().filter(pod -> Boolean.TRUE.equals(pod.get("ready"))).count();
        int total = Math.max(wanted, servers.size());

        Runtime runtime;
        if (pods.isEmpty()) {
            runtime = readMissing(cluster, now);
        } else if (ready >= total) {
            runtime = RUNNING;
        } else if (ready > 0) {
            runtime = isOlderThanPatience(text(cluster.get("createdAt")), now)
                    ? new Runtime(State.RUNNING, "The database works, but not all of its servers are running.", "")
                    : STARTING;
        } else {
            runtime = readPod(pods.stream().filter(DatabaseRuntimeService::isBroken).findFirst().orElse(pods.getFirst()), now);
        }
        return new ClusterRuntime(runtime, ready, total);
    }

    private static Runtime readMissing(Map<String, Object> database, Instant now) {
        return isOlderThanPatience(text(database.get("createdAt")), now)
                ? new Runtime(State.FAILED, "The database was not created on the cluster. Check that Argo CD is running there.", "")
                : new Runtime(State.PROVISIONING, "Waiting for the cluster to create the database.", "");
    }

    private static boolean isBroken(Map<String, Object> pod) {
        return !Boolean.TRUE.equals(pod.get("ready")) && (BROKEN.contains(text(pod.get("reason")))
                || pod.get("restarts") instanceof Number restarts && restarts.intValue() > 1);
    }

    private static Runtime readPod(Map<String, Object> pod, Instant now) {
        if (Boolean.TRUE.equals(pod.get("ready"))) {
            return RUNNING;
        }
        String reason = text(pod.get("reason"));
        if (isBroken(pod)) {
            return new Runtime(State.FAILED, switch (reason) {
                case "OOMKilled" -> "The database needs more memory than its size allows.";
                case "ImagePullBackOff", "ErrImagePull", "InvalidImageName" -> "The cluster cannot download this database version.";
                default -> "The database starts but stops again.";
            }, reason);
        }
        if (reason.equals("Unschedulable") && isOlderThanPatience(text(pod.get("creationTimestamp")), now)) {
            return new Runtime(State.FAILED, "The cluster has no room for the database. It needs more free CPU, memory or storage.", reason);
        }
        if (reason.equals("ContainerCreating") && isOlderThanPatience(text(pod.get("creationTimestamp")), now)) {
            return new Runtime(State.PROVISIONING,
                    "The database is still waiting for its disk, its download or the certificate of its internet address.", reason);
        }
        return reason.isEmpty() ? STARTING : new Runtime(STARTING.state(), STARTING.message(), reason);
    }

    /** Whether the public address accepts encrypted connections and shows a valid certificate for its name. */
    public boolean acceptsPublicConnections(String host, int port, String engine) {
        try (Socket plain = new Socket()) {
            plain.connect(new InetSocketAddress(host, port), PUBLIC_CHECK_TIMEOUT_MS);
            plain.setSoTimeout(PUBLIC_CHECK_TIMEOUT_MS);
            if ("SQLSERVER".equals(engine)) {
                return insistsOnEncryption(plain);
            }
            if ("MYSQL".equals(engine)) {
                askMySqlForEncryption(plain);
            }
            try (SSLSocket encrypted = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, host, port, true)) {
                SSLParameters parameters = encrypted.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                if ("POSTGRESQL".equals(engine)) {
                    parameters.setApplicationProtocols(new String[]{"postgresql"});
                }
                encrypted.setSSLParameters(parameters);
                encrypted.startHandshake();
                return true;
            }
        } catch (IOException ex) {
            log.info("The public address {}:{} does not work yet: {}", host, port, ex.getMessage());
            return false;
        }
    }

    /** A MySQL server speaks first; only then can a client ask to go on encrypted. */
    private static void askMySqlForEncryption(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        int length = in.readUnsignedByte() | in.readUnsignedByte() << 8 | in.readUnsignedByte() << 16;
        in.readUnsignedByte();
        if (length > 4096 || in.readNBytes(length).length != length) {
            throw new IOException("This is not a MySQL server.");
        }
        ByteBuffer request = ByteBuffer.allocate(36).order(ByteOrder.LITTLE_ENDIAN);
        request.putInt(32 | 1 << 24); // 32 bytes, second message of the conversation
        request.putInt(0x0000_8A00); // protocol 4.1, encryption, secure password
        request.putInt(1 << 24).put((byte) 45);
        socket.getOutputStream().write(request.array());
    }

    /**
     * SQL Server hides its encryption inside its own messages, so ask only whether it insists on it. Its
     * certificate is certain: the pod does not start without one.
     */
    private static boolean insistsOnEncryption(Socket socket) throws IOException {
        socket.getOutputStream().write(new byte[]{
                0x12, 1, 0, 26, 0, 0, 1, 0, // first message, 26 bytes
                0, 0, 11, 0, 6, 1, 0, 17, 0, 1, (byte) 0xFF, // where to find version and encryption
                0, 0, 0, 0, 0, 0, 0}); // no version, and rather no encryption
        DataInputStream in = new DataInputStream(socket.getInputStream());
        byte[] header = new byte[8];
        in.readFully(header);
        byte[] answer = new byte[Math.max(0, ByteBuffer.wrap(header).getShort(2) - 8)];
        in.readFully(answer);
        for (int i = 0; i + 5 <= answer.length && answer[i] != (byte) 0xFF; i += 5) {
            int offset = ByteBuffer.wrap(answer).getShort(i + 1);
            if (answer[i] == 1 && offset >= 0 && offset < answer.length) {
                return answer[offset] == 3; // "encryption is required"
            }
        }
        return false;
    }

    private static boolean isOlderThanPatience(String timestamp, Instant now) {
        try {
            return Instant.parse(timestamp).plus(PATIENCE).isBefore(now);
        } catch (DateTimeParseException ex) {
            return false;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }
}

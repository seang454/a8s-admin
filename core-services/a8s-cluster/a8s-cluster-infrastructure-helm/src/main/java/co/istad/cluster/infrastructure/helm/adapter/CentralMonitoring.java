package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.port.output.CentralMonitoringPort;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Uses the limited login that the "a8s-central-access" Ansible task creates. */
@Component
@RequiredArgsConstructor
@Slf4j
public class CentralMonitoring implements CentralMonitoringPort {

    static final String NAMESPACE = "monitoring";
    /** Only customers' clusters. The central cluster's own line lives in "thanos-querier-sd", out of reach. */
    static final String LIST = "thanos-querier-sd-clients";
    static final String FILE = "clients.json";
    /** What the separate checker connects to. */
    static final String CANDIDATES = "thanos-checker-sd";
    private static final String CHECKER = "/api/v1/namespaces/" + NAMESPACE + "/services/http:thanos-checker:10902/proxy";
    private static final String THANOS = "/api/v1/namespaces/" + NAMESPACE + "/services/http:thanos-querier:10902/proxy";

    private final PlatformTelemetryProperties properties;
    private final ObjectMapper json = new ObjectMapper();
    private KubernetesClient client;
    private long clientFrom;
    private final Map<String, Long> checkingFrom = new ConcurrentHashMap<>();
    private volatile boolean checkerWorks = true;

    @Override
    public boolean isConfigured() {
        String path = properties.getCentralMonitoringKubeconfigPath();
        if (path == null || path.isBlank()) return false;
        // Nobody chose the usual place, so nothing there means "no login". A chosen path must exist, or it is an error.
        Path file = Path.of(path.trim());
        return !file.equals(usualPlace()) || Files.exists(file);
    }

    static Path usualPlace() {
        return Path.of(System.getProperty("user.home"), ".kube", "a8s-central.kubeconfig");
    }

    @Override
    public void replaceTargets(List<String> addresses) {
        if (write(LIST, addresses)) log.info("Central Thanos now reads {} customer cluster(s).", addresses.size());
    }

    @Override
    public void replaceCandidates(List<String> addresses) {
        try {
            write(CANDIDATES, addresses);
        } catch (RuntimeException ex) {
            checkerWorks = false;
            throw ex;
        }
        checkingFrom.keySet().retainAll(addresses);
        addresses.forEach(address -> checkingFrom.putIfAbsent(address, System.currentTimeMillis()));
    }

    @Override
    public Map<String, List<String>> seenByChecker() {
        try {
            Map<String, List<String>> seen = seen(CHECKER);
            checkerWorks = true;
            return seen;
        } catch (RuntimeException ex) {
            checkerWorks = false;
            throw ex;
        }
    }

    @Override
    public Map<String, List<String>> seenByThanos() {
        return seen(THANOS);
    }

    /** @return false when nobody but an admin can approve a cluster at the moment */
    boolean checksCandidates() {
        return isConfigured() && checkerWorks;
    }

    /** @return how long the checker has been trying this address; 0 when it has not started */
    long checkingSeconds(String address) {
        Long from = checkingFrom.get(address);
        return from == null ? 0 : (System.currentTimeMillis() - from) / 1000;
    }

    private Map<String, List<String>> seen(String service) {
        try {
            Map<String, List<String>> seen = new HashMap<>();
            for (JsonNode kind : json.readTree(read(service, "/api/v1/stores")).path("data")) {
                for (JsonNode store : kind) {
                    if (!store.path("lastError").asText("").isEmpty() && !store.path("lastError").isNull()) continue;
                    List<String> ids = new ArrayList<>();
                    store.path("labelSets").forEach(labels -> ids.add(labels.path("cluster_id").asText("")));
                    seen.put(store.path("name").asText(), ids);
                }
            }
            return seen;
        } catch (IOException ex) {
            throw new IllegalStateException(ex.getMessage(), ex);
        }
    }

    /** @return whether anything had to change */
    private boolean write(String name, List<String> addresses) {
        String wanted = render(addresses);
        try {
            var list = client().configMaps().inNamespace(NAMESPACE).withName(name);
            ConfigMap current = list.get();
            if (current == null) {
                throw new IllegalStateException("The list '" + name + "' does not exist on the central cluster. Run the Ansible playbook there first.");
            }
            if (current.getData() != null && wanted.equals(current.getData().get(FILE))) return false;
            list.edit(map -> {
                Map<String, String> data = new LinkedHashMap<>(map.getData() != null ? map.getData() : Map.of());
                data.put(FILE, wanted);
                map.setData(data);
                return map;
            });
            return true;
        } catch (KubernetesClientException ex) {
            throw new IllegalStateException(explain(ex), ex);
        }
    }

    /** Reads a path of the Thanos API through the Kubernetes API, so Thanos needs no public address. */
    String readThanos(String path) throws IOException {
        return read(THANOS, path);
    }

    private String read(String service, String path) throws IOException {
        try {
            String answer = client().raw(service + path);
            if (answer == null) {
                throw new IOException((service.equals(THANOS) ? "Thanos" : "The checker") + " was not found on the central cluster. Run the Ansible playbook there again.");
            }
            return answer;
        } catch (KubernetesClientException | IllegalStateException ex) {
            throw new IOException(ex instanceof KubernetesClientException k ? explain(k) : ex.getMessage(), ex);
        }
    }

    private String render(List<String> addresses) {
        try {
            return json.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(List.of(Map.of("targets", addresses.stream().distinct().sorted().toList())));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String explain(KubernetesClientException ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return "The server at that address could not prove that it is the central cluster. Create a new login file with Ansible.";
            }
        }
        return switch (ex.getCode()) {
            case 401 -> "The central cluster no longer accepts A8S's login. Create a new one with Ansible.";
            case 403 -> "A8S's login is not allowed to do this on the central cluster. Run the Ansible playbook again.";
            case -1, 0 -> "The central cluster cannot be reached. Check that its Kubernetes API is open to A8S.";
            default -> "The central cluster answered with an error (" + ex.getCode() + ").";
        };
    }

    /** One connection, opened again when the login file is replaced. */
    protected synchronized KubernetesClient client() {
        Path file = Path.of(properties.getCentralMonitoringKubeconfigPath().trim());
        try {
            long from = Files.getLastModifiedTime(file).toMillis();
            if (client == null || from != clientFrom) {
                close();
                client = connect(Files.readString(file));
                clientFrom = from;
            }
            return client;
        } catch (IOException ex) {
            throw new IllegalStateException("The login file for the central cluster cannot be read: " + file);
        }
    }

    static KubernetesClient connect(String kubeconfig) throws IOException {
        Config config = Config.fromKubeconfig(kubeconfig);
        config.setConnectionTimeout(5000);
        config.setRequestTimeout(10000);
        config.setRequestRetryBackoffLimit(1);
        KubernetesClientBuilder builder = new KubernetesClientBuilder().withConfig(config);
        String serverName = Serialization.yamlMapper().readTree(kubeconfig)
                .path("clusters").path(0).path("cluster").path("tls-server-name").asText("");
        if (!serverName.isEmpty()) {
            try {
                var trust = new NamedServerTrust(Base64.getMimeDecoder().decode(config.getCaCertData()), serverName);
                builder.withHttpClientBuilderConsumer(http -> http.sslContext(null, new TrustManager[]{trust}));
            } catch (GeneralSecurityException | RuntimeException ex) {
                throw new IOException("bad CA certificate", ex);
            }
        }
        return builder.build();
    }

    @PreDestroy
    synchronized void close() {
        if (client != null) client.close();
        client = null;
    }
}

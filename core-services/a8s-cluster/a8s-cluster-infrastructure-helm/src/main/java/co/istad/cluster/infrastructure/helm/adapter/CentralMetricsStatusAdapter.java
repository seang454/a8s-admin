package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterMetricsStatus;
import co.istad.cluster.service.dto.ClusterMetricsStatus.State;
import co.istad.cluster.service.port.output.ClusterMetricsStatusPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Asks central monitoring when it last saw a cluster, instead of guessing from an open port. */
@Component
@RequiredArgsConstructor
@Slf4j
public class CentralMetricsStatusAdapter implements ClusterMetricsStatusPort {

    /** Prometheus itself treats a series as gone after five minutes without a new value. */
    private static final long STALE_AFTER_SECONDS = 300;
    private static final long CACHE_MILLIS = 15_000;
    /** The list takes up to two minutes to reach the checker, so silence means little before that. */
    private static final long UNREACHABLE_AFTER_SECONDS = 300;

    private final PlatformTelemetryProperties properties;
    private final CentralMonitoring central;
    private OpenPortCheck openPort = new OpenPortCheck();
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

    /** @param setup mode and address, so a change shows at once */
    private record Cached(ClusterMetricsStatus status, String setup, long until) {}

    @Override
    public ClusterMetricsStatus check(ClusterAggregate cluster) {
        String chosen = cluster.getSpokeMetricsMode();
        String mode = (chosen != null && !chosen.isBlank() ? chosen : properties.getSpokeMetricsMode()).trim().toLowerCase();
        String address = "remote_write".equals(mode) ? null : cluster.metricsAddress();
        String setup = mode + " " + address + " " + cluster.metricsApproved() + " " + cluster.metricsRefused()
                + " " + cluster.metricsProblemNow();
        long now = System.currentTimeMillis();
        Cached cached = cache.get(cluster.getId());
        if (cached != null && cached.until() > now && cached.setup().equals(setup)) {
            return cached.status();
        }
        // Side by side: a port that is closed as it should be takes three seconds to say so.
        var open = CompletableFuture.supplyAsync(() -> address != null && properties.isCheckOpenGrpcPort()
                && cluster.getStatus() == ClusterStatus.ACTIVE
                && openPort.isOpen(cluster.getMetricsHost(), Integer.parseInt(address.substring(address.lastIndexOf(':') + 1))));
        ClusterMetricsStatus status = ask(cluster, mode, address);
        if (open.join()) {
            String allowed = properties.getCentralEgressIp();
            status = status.openToOthers(allowed != null && !allowed.isBlank() ? allowed.trim() : null);
        }
        cache.values().removeIf(entry -> entry.until() <= now);
        cache.put(cluster.getId(), new Cached(status, setup, now + CACHE_MILLIS));
        return status;
    }

    private ClusterMetricsStatus ask(ClusterAggregate cluster, String mode, String address) {
        UUID clusterId = cluster.getId();
        // Sent metrics are stored in the central Prometheus; the others are only visible through Thanos.
        boolean sent = "remote_write".equals(mode);
        // What is still missing before central monitoring can even try, whatever it answers.
        State missing = sent ? null
                : address == null ? State.NO_ADDRESS
                : cluster.metricsRefused() ? State.REFUSED
                : !cluster.metricsApproved() ? notApproved(cluster, address) : null;
        try {
            Long secondsAgo = lastSeen(sent, clusterId);
            if (secondsAgo != null && secondsAgo <= STALE_AFTER_SECONDS) {
                return new ClusterMetricsStatus(State.RECEIVING, mode, secondsAgo, address);
            }
            State state = missing != null ? missing : sent ? State.NOT_RECEIVING : lookUp(address, clusterId);
            return new ClusterMetricsStatus(state, mode, secondsAgo, address);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.warn("Central monitoring did not answer about cluster {}: {}", clusterId, ex.getMessage());
        }
        return new ClusterMetricsStatus(missing != null ? missing : State.UNKNOWN, mode, null, address);
    }

    private State notApproved(ClusterAggregate cluster, String address) {
        String problem = cluster.metricsProblemNow();
        if (problem != null) return ClusterAggregate.WRONG_CLUSTER.equals(problem) ? State.WRONG_CLUSTER : State.NO_CLUSTER_ID;
        if (!central.checksCandidates()) return State.WAITING_APPROVAL;
        return central.checkingSeconds(address) < UNREACHABLE_AFTER_SECONDS ? State.CHECKING : State.UNREACHABLE;
    }

    /** What the central Thanos says about this address, which is in its list or not, and working or not. */
    private State lookUp(String address, UUID clusterId) throws IOException, InterruptedException {
        for (JsonNode kind : thanos("/api/v1/stores").path("data")) {
            for (JsonNode store : kind) {
                if (!address.equalsIgnoreCase(store.path("name").asText())) continue;
                for (JsonNode labels : store.path("labelSets")) {
                    String answers = labels.path("cluster_id").asText("");
                    if (!answers.isEmpty() && !answers.equals(clusterId.toString())) return State.WRONG_CLUSTER;
                }
                return State.NOT_RECEIVING;
            }
        }
        return State.WAITING;
    }

    private JsonNode thanos(String path) throws IOException, InterruptedException {
        return central.isConfigured() ? check(central.readThanos(path), "Thanos") : read(properties.getCentralThanosEndpoint(), path);
    }

    /** @return seconds since the last value, or null when there was none in six hours */
    private Long lastSeen(boolean sent, UUID clusterId) throws IOException, InterruptedException {
        String series = "timestamp(up{cluster_id=\"" + clusterId + "\"})";
        String query = "max(" + series + ") or max(max_over_time(" + series + "[6h:1m]))";
        String path = "/api/v1/query?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8);
        JsonNode body = sent ? read(properties.getCentralPrometheusUrl(), path) : thanos(path);
        JsonNode sample = body.path("data").path("result").path(0).path("value");
        if (!sample.has(1)) return null;
        // Both come from the central clock, so this machine's clock does not matter.
        return Math.max(0, Math.round(sample.get(0).asDouble() - Double.parseDouble(sample.get(1).asText())));
    }

    private JsonNode read(String baseUrl, String path) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl.trim().replaceAll("/+$", "") + path))
                .timeout(Duration.ofSeconds(8)).header("Accept", "application/json");
        String user = properties.getCentralQueryUser();
        if (user != null && !user.isBlank()) {
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (user.trim() + ":" + properties.getCentralQueryPassword()).getBytes(StandardCharsets.UTF_8)));
        }
        HttpResponse<String> response = http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException(baseUrl + " answered " + response.statusCode());
        }
        return check(response.body(), baseUrl);
    }

    private JsonNode check(String answer, String from) throws IOException {
        JsonNode body = json.readTree(answer);
        if (!"success".equals(body.path("status").asText())) {
            throw new IOException(from + " could not run the query");
        }
        return body;
    }
}

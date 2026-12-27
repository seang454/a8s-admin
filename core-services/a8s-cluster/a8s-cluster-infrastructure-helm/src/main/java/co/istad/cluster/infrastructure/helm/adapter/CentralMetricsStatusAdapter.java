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

    private final PlatformTelemetryProperties properties;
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
        String address = "remote_write".equals(mode) || cluster.getMetricsHost() == null || cluster.getMetricsHost().isBlank()
                ? null : cluster.getMetricsHost() + ":" + (cluster.getMetricsPort() != null ? cluster.getMetricsPort() : 30901);
        String setup = mode + " " + address;
        long now = System.currentTimeMillis();
        Cached cached = cache.get(cluster.getId());
        if (cached != null && cached.until() > now && cached.setup().equals(setup)) {
            return cached.status();
        }
        // Side by side: a port that is closed as it should be takes three seconds to say so.
        var open = CompletableFuture.supplyAsync(() -> address != null && properties.isCheckOpenGrpcPort()
                && cluster.getStatus() == ClusterStatus.ACTIVE
                && openPort.isOpen(cluster.getMetricsHost(), Integer.parseInt(address.substring(address.lastIndexOf(':') + 1))));
        ClusterMetricsStatus status = ask(cluster.getId(), mode, address);
        if (open.join()) {
            String allowed = properties.getCentralEgressIp();
            status = status.openToOthers(allowed != null && !allowed.isBlank() ? allowed.trim() : null);
        }
        cache.values().removeIf(entry -> entry.until() <= now);
        cache.put(cluster.getId(), new Cached(status, setup, now + CACHE_MILLIS));
        return status;
    }

    private ClusterMetricsStatus ask(UUID clusterId, String mode, String address) {
        // Sent metrics are stored in the central Prometheus; the others are only visible through Thanos.
        boolean sent = "remote_write".equals(mode);
        try {
            Long secondsAgo = lastSeen(sent ? properties.getCentralPrometheusUrl() : properties.getCentralThanosEndpoint(), clusterId);
            if (secondsAgo != null && secondsAgo <= STALE_AFTER_SECONDS) {
                return new ClusterMetricsStatus(State.RECEIVING, mode, secondsAgo, address);
            }
            State state = sent ? State.NOT_RECEIVING
                    : address == null ? State.NO_ADDRESS
                    : isListed(address) ? State.NOT_RECEIVING : State.WAITING;
            return new ClusterMetricsStatus(state, mode, secondsAgo, address);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.warn("Central monitoring did not answer about cluster {}: {}", clusterId, ex.getMessage());
        }
        // Without an address there is something the owner can do, whatever the central side says.
        return new ClusterMetricsStatus(!sent && address == null ? State.NO_ADDRESS : State.UNKNOWN, mode, null, address);
    }

    /** Whether the central Thanos has this address in its list, working or not. */
    private boolean isListed(String address) throws IOException, InterruptedException {
        for (JsonNode kind : read(properties.getCentralThanosEndpoint(), "/api/v1/stores").path("data")) {
            for (JsonNode store : kind) {
                if (address.equalsIgnoreCase(store.path("name").asText())) return true;
            }
        }
        return false;
    }

    /** @return seconds since the last value, or null when there was none in six hours */
    private Long lastSeen(String baseUrl, UUID clusterId) throws IOException, InterruptedException {
        String series = "timestamp(up{cluster_id=\"" + clusterId + "\"})";
        String query = "max(" + series + ") or max(max_over_time(" + series + "[6h:1m]))";
        JsonNode body = read(baseUrl, "/api/v1/query?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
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
        JsonNode body = json.readTree(response.body());
        if (!"success".equals(body.path("status").asText())) {
            throw new IOException(baseUrl + " could not run the query");
        }
        return body;
    }
}

package co.istad.monitoring.application.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/**
 * Asks Thanos, which holds the metrics of every cluster. One answer takes over a second from far away,
 * so a page must start all its questions first and only then wait for the answers.
 */
@Slf4j
@Component
public class MetricsStoreClient {

    /** One time series of an answer. */
    public record Sample(JsonNode labels, double value) {
        public String label(String name) {
            return labels.path(name).asText("");
        }
    }

    /** The central Prometheus is small: with more at once it stops answering and gets restarted. */
    private static final int MAX_AT_ONCE = 6;
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final Duration KEEP = Duration.ofSeconds(30);
    private static final Duration RETRY_PAUSE = Duration.ofSeconds(1);

    private record Kept(CompletableFuture<JsonNode> answer, Instant until) {
    }

    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore free = new Semaphore(MAX_AT_ONCE);
    private final Map<String, Kept> kept = new ConcurrentHashMap<>();
    private final String baseUrl;
    private final String login;

    public MetricsStoreClient(
            ObjectMapper json,
            @Value("${monitoring.prometheus-url:https://prometheus.seang.shop}") String baseUrl,
            @Value("${monitoring.grafana-url:https://grafana.seang.shop}") String grafanaUrl,
            @Value("${monitoring.grafana-user:admin}") String grafanaUser,
            @Value("${monitoring.grafana-password:}") String grafanaPassword
    ) {
        this.json = json;
        this.baseUrl = withoutSlash(baseUrl);
        // Thanos has no public address of its own, so it is read through Grafana. Nobody else gets this login.
        this.login = this.baseUrl.startsWith(withoutSlash(grafanaUrl) + "/")
                ? "Basic " + Base64.getEncoder().encodeToString((grafanaUser + ":" + grafanaPassword).getBytes(StandardCharsets.UTF_8))
                : null;
    }

    /** Fails with an IOException inside the future when there is no answer, so nobody mistakes that for zero. */
    public CompletableFuture<List<Sample>> ask(String promql) {
        return start("/api/v1/query?query=" + encode(promql), promql).thenApply(result -> {
            List<Sample> samples = new ArrayList<>();
            for (JsonNode series : result) {
                samples.add(new Sample(series.path("metric"), number(series.path("value").path(1))));
            }
            return samples;
        });
    }

    /** The points of the first series: a timestamp and a value. */
    public CompletableFuture<List<Map<String, Object>>> askRange(String promql, long rangeSeconds, long stepSeconds) {
        long end = Instant.now().getEpochSecond() / 60 * 60; // a full minute, so the same question is asked once
        String path = "/api/v1/query_range?query=" + encode(promql)
                + "&start=" + (end - rangeSeconds) + "&end=" + end + "&step=" + stepSeconds;
        return start(path, promql).thenApply(result -> {
            List<Map<String, Object>> points = new ArrayList<>();
            for (JsonNode pair : result.path(0).path("values")) {
                Map<String, Object> point = new LinkedHashMap<>();
                point.put("timestamp", Instant.ofEpochSecond(pair.path(0).asLong()).toString());
                point.put("value", Math.round(number(pair.path(1)) * 10000.0) / 10000.0);
                points.add(point);
            }
            return points;
        });
    }

    /** Everybody who asks the same within half a minute shares one answer. A failed one is not kept. */
    private CompletableFuture<JsonNode> start(String path, String promql) {
        Instant now = Instant.now();
        kept.values().removeIf(entry -> entry.until().isBefore(now) || entry.answer().isCompletedExceptionally());
        // A copy, so a caller that gives up waiting does not end the answer of the others.
        return kept.computeIfAbsent(path, key -> new Kept(send(path, promql), now.plus(KEEP))).answer().copy();
    }

    private CompletableFuture<JsonNode> send(String path, String promql) {
        CompletableFuture<JsonNode> answer = new CompletableFuture<>();
        threads.execute(() -> {
            try {
                free.acquire();
                try {
                    answer.complete(get(path));
                } finally {
                    free.release();
                }
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                log.warn("No answer from the metrics store for [{}]: {}", promql, ex.toString());
                answer.completeExceptionally(ex);
            }
        });
        return answer;
    }

    /**
     * When one of its sources does not answer, Thanos still reports success, with a warning and whatever is left.
     * Nothing at all then means "could not look", not "there is nothing".
     */
    private JsonNode get(String path) throws IOException, InterruptedException {
        JsonNode answer = request(path);
        if (isIncomplete(answer)) {
            Thread.sleep(RETRY_PAUSE);
            answer = request(path);
            if (isIncomplete(answer)) {
                throw new IOException("incomplete: " + answer.path("warnings").path(0).asText());
            }
        }
        return answer.path("data").path("result");
    }

    private static boolean isIncomplete(JsonNode answer) {
        return !answer.path("warnings").isEmpty() && answer.path("data").path("result").isEmpty();
    }

    private JsonNode request(String path) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(TIMEOUT);
        if (login != null) {
            request.header("Authorization", login);
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("status " + response.statusCode());
        }
        return json.readTree(response.body());
    }

    private static double number(JsonNode value) {
        try {
            double parsed = Double.parseDouble(value.asText("0"));
            return Double.isFinite(parsed) ? parsed : 0.0;
        } catch (NumberFormatException ex) {
            return 0.0;
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String withoutSlash(String url) {
        return url.trim().replaceAll("/+$", "");
    }
}

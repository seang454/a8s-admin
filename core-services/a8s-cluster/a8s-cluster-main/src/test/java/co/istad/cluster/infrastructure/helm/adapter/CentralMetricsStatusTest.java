package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterMetricsStatus;
import co.istad.cluster.service.dto.ClusterMetricsStatus.State;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CentralMetricsStatusTest {

    private final PlatformTelemetryProperties properties = new PlatformTelemetryProperties();
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final List<String> asked = new ArrayList<>();
    private HttpServer central;
    private int status = 200;
    private String result = "[]";
    private String storeLabels = "[]";

    @BeforeEach
    void start() throws Exception {
        central = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        central.createContext("/", exchange -> {
            asked.add(exchange.getRequestURI().getPath() + " " + exchange.getRequestHeaders().getFirst("Authorization")
                    + " " + exchange.getRequestURI().getQuery());
            byte[] body = exchange.getRequestURI().getPath().endsWith("/stores")
                    ? ("{\"status\":\"success\",\"data\":{\"sidecar\":[{\"name\":\"103.78.129.232:30901\",\"lastError\":\"timeout\",\"labelSets\":" + storeLabels + "}]}}").getBytes(StandardCharsets.UTF_8)
                    : ("{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":" + result + "}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        central.start();
        String base = "http://127.0.0.1:" + central.getAddress().getPort();
        properties.setCentralPrometheusUrl(base + "/prometheus/");
        properties.setCentralThanosEndpoint(base + "/thanos");
        cluster.setId(UUID.randomUUID());
    }

    @AfterEach
    void stop() {
        central.stop(0);
    }

    private ClusterMetricsStatus check(String mode) {
        cluster.setSpokeMetricsMode(mode);
        return new CentralMetricsStatusAdapter(properties, new CentralMonitoring(properties)).check(cluster);
    }

    private void lastSeen(int secondsAgo) {
        result = "[{\"metric\":{},\"value\":[1798390233.8,\"" + (1798390233.8 - secondsAgo) + "\"]}]";
    }

    @Test
    void recentMetricsMeanReceiving() {
        lastSeen(48);
        assertThat(check("remote_write")).isEqualTo(new ClusterMetricsStatus(State.RECEIVING, "remote_write", 48L, null));
        assertThat(asked.get(0)).startsWith("/prometheus/api/v1/query").contains(cluster.getId().toString());
    }

    @Test
    void oldOrMissingMetricsMeanNotReceiving() {
        lastSeen(3633);
        assertThat(check("remote_write")).isEqualTo(new ClusterMetricsStatus(State.NOT_RECEIVING, "remote_write", 3633L, null));
        result = "[]";
        assertThat(check("remote_write")).isEqualTo(new ClusterMetricsStatus(State.NOT_RECEIVING, "remote_write", null, null));
    }

    @Test
    void sidecarClustersAreLookedUpInThanosWhichIsTheDefault() {
        lastSeen(5);
        assertThat(check(null).mode()).isEqualTo("thanos_sidecar");
        assertThat(asked.get(0)).startsWith("/thanos/api/v1/query");
    }

    @Test
    void grpcSaysWhatIsStillMissing() {
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.NO_ADDRESS);
        cluster.setMetricsHost("103.78.129.99");
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.WAITING_APPROVAL);
        cluster.decideMetrics(false);
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.REFUSED);
        cluster.decideMetrics(true);
        assertThat(check("thanos_sidecar")).isEqualTo(new ClusterMetricsStatus(State.WAITING, "thanos_sidecar", null, "103.78.129.99:30901"));
        cluster.setMetricsHost("103.78.129.232");
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.WAITING_APPROVAL); // a new address, a new decision
        cluster.decideMetrics(true);
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.NOT_RECEIVING);
        storeLabels = "[{\"cluster_id\":\"" + UUID.randomUUID() + "\"}]";
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.WRONG_CLUSTER);
        storeLabels = "[{\"cluster_id\":\"" + cluster.getId() + "\"}]";
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.NOT_RECEIVING);
        lastSeen(3);
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.RECEIVING);
    }

    @Test
    void aSilentCentralSideNeverMakesTheClusterLookOffline() {
        cluster.setMetricsHost("103.78.129.232");
        cluster.decideMetrics(true);
        status = 523;
        assertThat(check("thanos_sidecar").state()).isEqualTo(State.UNKNOWN);
        properties.setCentralPrometheusUrl("http://127.0.0.1:1");
        assertThat(check("remote_write").state()).isEqualTo(State.UNKNOWN);
    }

    @Test
    void aPasswordIsSentOnceConfiguredAndAnswersAreReused() {
        properties.setCentralQueryUser("viewer");
        properties.setCentralQueryPassword("example");
        lastSeen(5);
        cluster.setSpokeMetricsMode("remote_write");
        var adapter = new CentralMetricsStatusAdapter(properties, new CentralMonitoring(properties));
        adapter.check(cluster);
        adapter.check(cluster);
        assertThat(asked).hasSize(1);
        assertThat(asked.get(0)).contains(" Basic ");
    }
}

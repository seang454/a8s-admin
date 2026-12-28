package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class MonitoringModeTest {

    private final FakeKubernetes k8s = new FakeKubernetes();
    private final ClusterAggregate cluster = new ClusterAggregate();

    private void bootstrapWith(String mode) {
        run("deployPrometheusWithThanosSidecar", mode);
    }

    private void run(String step, String mode) {
        cluster.setId(new UUID(1, 2));
        cluster.setName("managed");
        cluster.setSpokeMetricsMode(mode);
        var adapter = new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());
        try (KubernetesClient client = new KubernetesClientBuilder()
                .withConfig(new ConfigBuilder(Config.empty()).withMasterUrl("https://kubernetes.default.svc").withHttp2Disable(true).build())
                .withHttpClientFactory(new AgentProxyHttpClientFactory(cluster.getId(), k8s)).build()) {
            ReflectionTestUtils.invokeMethod(adapter, step, client, cluster);
        }
    }

    private boolean sendsMetricsOut() {
        return k8s.get("/configmaps/prometheus-config").at("/data/prometheus.yml").asText().contains("remote_write:");
    }

    private boolean portIsOpen() {
        return k8s.has("/services/prometheus-thanos-grpc");
    }

    private String restartMarker() {
        return k8s.get("/statefulsets/prometheus-server")
                .at("/spec/template/metadata/annotations/platform.devops~1config-checksum").asText();
    }

    @Test
    void switchingModesChangesTheSettingsRestartsPrometheusAndClosesThePort() {
        bootstrapWith("thanos_sidecar");
        assertThat(portIsOpen()).isTrue();
        assertThat(sendsMetricsOut()).isFalse();
        String before = restartMarker();

        bootstrapWith("remote_write");
        assertThat(portIsOpen()).isFalse();
        assertThat(sendsMetricsOut()).isTrue();
        assertThat(restartMarker()).isNotEqualTo(before);

        bootstrapWith("thanos_sidecar");
        assertThat(portIsOpen()).isTrue();
        assertThat(sendsMetricsOut()).isFalse();
    }

    @Test
    void onlyCustomersAppsAreProfiled() {
        run("deployTelemetryShippers", "thanos_sidecar");
        String collector = k8s.get("/configmaps/alloy-config").at("/data/config.alloy").asText();
        String targets = collector.substring(collector.indexOf("discovery.relabel \"ebpf_pods\""), collector.indexOf("pyroscope.ebpf"));
        assertThat(targets).containsPattern("__meta_kubernetes_namespace\"\\]\\s+regex\\s+= \"ws-\\.\\+\"\\s+action\\s+= \"keep\"");
    }
}

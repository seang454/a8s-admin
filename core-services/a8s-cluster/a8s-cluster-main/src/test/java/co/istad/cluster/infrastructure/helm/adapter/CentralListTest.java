package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.application.scheduler.CentralTargetsScheduler;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterMetricsStatus.State;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The central cluster is a fake one; the code that talks to it is the real one. */
class CentralListTest {

    private static final String LIST = "/api/v1/namespaces/monitoring/configmaps/thanos-querier-sd-clients";
    private final FakeKubernetes k8s = new FakeKubernetes();
    private final PlatformTelemetryProperties properties = new PlatformTelemetryProperties();
    private final KubernetesClient client = new KubernetesClientBuilder()
            .withConfig(new ConfigBuilder(Config.empty()).withMasterUrl("https://kubernetes.default.svc").withHttp2Disable(true).build())
            .withHttpClientFactory(new AgentProxyHttpClientFactory(UUID.randomUUID(), k8s)).build();
    private final CentralMonitoring central = new CentralMonitoring(properties) {
        @Override
        protected KubernetesClient client() {
            return client;
        }
    };
    private final List<ClusterAggregate> clusters = new ArrayList<>();
    private final ClusterRepositoryPort repository = mock(ClusterRepositoryPort.class);
    private final CentralTargetsScheduler scheduler = new CentralTargetsScheduler(repository, central);

    @BeforeEach
    void setUp() {
        properties.setCentralMonitoringKubeconfigPath("central.kubeconfig");
        k8s.add(LIST, "ConfigMap", "ansible", "{\"data\":{\"clients.json\":\"[]\"}}");
        when(repository.findAll()).thenReturn(clusters);
    }

    private ClusterAggregate cluster(String host, ClusterStatus status, String ownership) {
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setSpokeMetricsMode("thanos_sidecar");
        cluster.setMetricsHost(host);
        cluster.setStatus(status);
        cluster.setOwnershipType(ownership);
        clusters.add(cluster);
        return cluster;
    }

    private String list() {
        return k8s.objects.get(LIST).at("/data/clients.json").asText().replaceAll("\\s", "");
    }

    @Test
    void onlyApprovedRunningClustersAreListed() {
        cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC").decideMetrics(true);
        cluster("203.0.113.2", ClusterStatus.ACTIVE, "BYOC");
        cluster("203.0.113.3", ClusterStatus.ACTIVE, "BYOC").decideMetrics(false);
        cluster("203.0.113.4", ClusterStatus.ACTIVE, "MANAGED");
        cluster("203.0.113.5", ClusterStatus.DELETING, "BYOC").decideMetrics(true);
        cluster(null, ClusterStatus.ACTIVE, "MANAGED");
        scheduler.sync();
        assertThat(list()).isEqualTo("[{\"targets\":[\"203.0.113.1:30901\",\"203.0.113.4:30901\"]}]");
        assertThat(scheduler.state().error()).isNull();
        assertThat(scheduler.state().listed()).isEqualTo(2);
    }

    @Test
    void theListFollowsEveryChange() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        cluster.decideMetrics(true);
        scheduler.sync();
        assertThat(list()).contains("203.0.113.1:30901");

        cluster.setMetricsHost("203.0.113.9"); // not approved
        scheduler.sync();
        assertThat(list()).isEqualTo("[{\"targets\":[]}]");

        cluster.decideMetrics(true);
        scheduler.sync();
        assertThat(list()).contains("203.0.113.9:30901");

        clusters.clear();
        scheduler.sync();
        assertThat(list()).isEqualTo("[{\"targets\":[]}]");
    }

    @Test
    void theListThatAnsibleCreatesEmptyIsFilled() {
        k8s.add(LIST, "ConfigMap", "ansible", "{}");
        cluster("203.0.113.1", ClusterStatus.ACTIVE, "MANAGED");
        scheduler.sync();
        assertThat(scheduler.state().error()).isNull();
        assertThat(list()).contains("203.0.113.1:30901");
    }

    @Test
    void nothingIsWrittenWhenNothingChanged() {
        cluster("203.0.113.1", ClusterStatus.ACTIVE, "MANAGED");
        scheduler.sync();
        int writes = k8s.writes.size();
        scheduler.sync();
        assertThat(k8s.writes).hasSize(writes);
        assertThat(k8s.writes).allMatch(write -> write.endsWith("configmaps/thanos-querier-sd-clients"));
    }

    @Test
    void aFailureKeepsTheListAndIsExplained() {
        cluster("203.0.113.1", ClusterStatus.ACTIVE, "MANAGED");
        scheduler.sync();
        when(repository.findAll()).thenThrow(new IllegalStateException("database is down"));
        scheduler.sync();
        assertThat(list()).contains("203.0.113.1:30901");
        assertThat(scheduler.state().error()).contains("database is down");

        org.mockito.Mockito.reset(repository);
        when(repository.findAll()).thenReturn(clusters);
        k8s.objects.remove(LIST);
        scheduler.sync();
        assertThat(scheduler.state().error()).contains("Run the Ansible playbook");
    }

    @Test
    void withoutALoginNothingIsTried() {
        properties.setCentralMonitoringKubeconfigPath("");
        cluster("203.0.113.1", ClusterStatus.ACTIVE, "MANAGED");
        scheduler.sync();
        assertThat(k8s.writes).isEmpty();
        assertThat(scheduler.state().automatic()).isFalse();
    }

    @Test
    void theStatusIsReadThroughTheSameLogin() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.PENDING, "BYOC");
        k8s.proxied = "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":[1798390233.8,\"1798390229.8\"]}]}}";
        var status = new CentralMetricsStatusAdapter(properties, central).check(cluster);
        assertThat(status.state()).isEqualTo(State.RECEIVING);
        assertThat(status.lastSeenSecondsAgo()).isEqualTo(4);
    }

    @Test
    void aMissingLoginFileIsExplained() {
        properties.setCentralMonitoringKubeconfigPath("does-not-exist.kubeconfig");
        CentralTargetsScheduler real = new CentralTargetsScheduler(repository, new CentralMonitoring(properties));
        real.sync();
        assertThat(real.state().error()).contains("cannot be read").contains("does-not-exist.kubeconfig");
    }
}

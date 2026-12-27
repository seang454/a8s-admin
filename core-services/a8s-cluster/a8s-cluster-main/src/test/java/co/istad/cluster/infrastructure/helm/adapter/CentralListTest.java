package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.application.scheduler.CentralTargetsScheduler;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterMetricsStatus.State;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import co.istad.cluster.service.port.output.TrustedOwnersPort;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The central cluster is a fake one; the code that talks to it is the real one. */
class CentralListTest {

    private static final String LIST = "/api/v1/namespaces/monitoring/configmaps/thanos-querier-sd-clients";
    private static final String CANDIDATES = "/api/v1/namespaces/monitoring/configmaps/thanos-checker-sd";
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
    private final Set<UUID> trusted = new HashSet<>();
    private final TrustedOwnersPort owners = mock(TrustedOwnersPort.class);
    private final CentralTargetsScheduler scheduler = new CentralTargetsScheduler(repository, central, owners);

    @BeforeEach
    void setUp() {
        properties.setCentralMonitoringKubeconfigPath("central.kubeconfig");
        k8s.add(LIST, "ConfigMap", "ansible", "{\"data\":{\"clients.json\":\"[]\"}}");
        k8s.add(CANDIDATES, "ConfigMap", "ansible", "{}");
        answers("thanos-querier", Map.of());
        answers("thanos-checker", Map.of());
        when(owners.findAll()).thenReturn(trusted);
        remember();
    }

    private void remember() {
        when(repository.findAll()).thenReturn(clusters);
        when(repository.findById(any())).thenAnswer(call -> clusters.stream().filter(c -> c.getId().equals(call.getArgument(0))).findFirst());
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    }

    /** @param seen address to the labels of each part of its answer, as JSON; "down" for one that does not answer */
    private void answers(String service, Map<String, String> seen) {
        String stores = seen.entrySet().stream().map(e -> e.getValue().equals("down")
                ? "{\"name\":\"" + e.getKey() + "\",\"lastError\":\"connection refused\",\"labelSets\":[]}"
                : "{\"name\":\"" + e.getKey() + "\",\"lastError\":null,\"labelSets\":" + e.getValue() + "}").collect(Collectors.joining(","));
        k8s.services.put(service, "{\"status\":\"success\",\"data\":{\"sidecar\":[" + stores + "]}}");
    }

    private static String ids(Object... ids) {
        return Arrays.stream(ids).map(id -> id.equals("") ? "{\"region\":\"kh\"}" : "{\"cluster_id\":\"" + id + "\",\"region\":\"kh\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    private String candidates() {
        return k8s.objects.get(CANDIDATES).at("/data/clients.json").asText().replaceAll("\\s", "");
    }

    private State status(ClusterAggregate cluster) {
        String thanos = k8s.services.put("thanos-querier", "{\"status\":\"success\",\"data\":{\"result\":[]}}");
        try {
            return new CentralMetricsStatusAdapter(properties, central).check(cluster).state();
        } finally {
            k8s.services.put("thanos-querier", thanos);
        }
    }

    @Test
    void aClusterThatAnswersAsItselfIsApprovedWithoutAnybody() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        scheduler.sync();
        assertThat(candidates()).contains("203.0.113.1:30901");
        assertThat(list()).isEqualTo("[{\"targets\":[]}]"); // not near the real metrics before it passed
        assertThat(status(cluster)).isEqualTo(State.CHECKING);
        assertThat(scheduler.state().toDecide()).isZero();

        answers("thanos-checker", Map.of("203.0.113.1:30901", "down"));
        scheduler.sync();
        assertThat(cluster.metricsApproved()).isFalse();

        answers("thanos-checker", Map.of("203.0.113.1:30901", ids(cluster.getId())));
        scheduler.sync();
        assertThat(cluster.metricsApproved()).isTrue();
        assertThat(list()).contains("203.0.113.1:30901");
        scheduler.sync();
        assertThat(candidates()).isEqualTo("[{\"targets\":[]}]");
    }

    @Test
    void answeringAsAnotherClusterGoesToTheAdmin() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        // Also when its own ID is among them: it could still answer for the other customer.
        for (String answer : List.of(ids(UUID.randomUUID()), ids(cluster.getId(), UUID.randomUUID()))) {
            answers("thanos-checker", Map.of("203.0.113.1:30901", answer));
            scheduler.sync();
            assertThat(cluster.metricsProblemNow()).isEqualTo(ClusterAggregate.WRONG_CLUSTER);
            assertThat(scheduler.needsAdmin(cluster)).isTrue();
            assertThat(scheduler.state().toDecide()).isEqualTo(1);
            assertThat(status(cluster)).isEqualTo(State.WRONG_CLUSTER);
            assertThat(list()).isEqualTo("[{\"targets\":[]}]");
        }
        // Repaired by its owner: no admin needed.
        answers("thanos-checker", Map.of("203.0.113.1:30901", ids(cluster.getId())));
        scheduler.sync();
        assertThat(cluster.metricsApproved()).isTrue();
        assertThat(scheduler.state().toDecide()).isZero();
    }

    @Test
    void anAnswerWithoutAnIdIsNeverApproved() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        for (String answer : List.of("[]", ids(""), ids(cluster.getId(), ""))) {
            answers("thanos-checker", Map.of("203.0.113.1:30901", answer));
            scheduler.sync();
            assertThat(cluster.metricsApproved()).isFalse();
            assertThat(status(cluster)).isEqualTo(State.NO_CLUSTER_ID);
            assertThat(scheduler.needsAdmin(cluster)).isFalse();
        }
    }

    @Test
    void anApprovedClusterThatTurnsIntoAnotherOneIsTakenOff() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        cluster.decideMetrics(true);
        answers("thanos-querier", Map.of("203.0.113.1:30901", ids(cluster.getId())));
        scheduler.sync();
        assertThat(list()).contains("203.0.113.1:30901");

        answers("thanos-querier", Map.of("203.0.113.1:30901", "down")); // offline is no reason
        scheduler.sync();
        assertThat(list()).contains("203.0.113.1:30901");

        answers("thanos-querier", Map.of("203.0.113.1:30901", ids(UUID.randomUUID())));
        scheduler.sync();
        assertThat(list()).isEqualTo("[{\"targets\":[]}]");
        assertThat(scheduler.needsAdmin(cluster)).isTrue();
    }

    @Test
    void refusedClustersAreNotEvenChecked() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        cluster.decideMetrics(false);
        answers("thanos-checker", Map.of("203.0.113.1:30901", ids(cluster.getId())));
        scheduler.sync();
        assertThat(candidates()).isEqualTo("[{\"targets\":[]}]");
        assertThat(cluster.metricsRefused()).isTrue();
    }

    @Test
    void trustedOwnersSkipTheQueueEvenWithoutALogin() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        ClusterAggregate stranger = cluster("203.0.113.2", ClusterStatus.ACTIVE, "BYOC");
        cluster.setWorkspaceId(UUID.randomUUID());
        stranger.setWorkspaceId(UUID.randomUUID());
        trusted.add(cluster.getWorkspaceId());
        properties.setCentralMonitoringKubeconfigPath("");
        scheduler.sync();
        assertThat(cluster.metricsApproved()).isTrue();
        assertThat(stranger.metricsApproved()).isFalse();
        assertThat(scheduler.needsAdmin(stranger)).isTrue(); // nothing checks it, so an admin has to
        assertThat(status(stranger)).isEqualTo(State.WAITING_APPROVAL);
    }

    @Test
    void aMissingCheckerIsExplainedAndTheRealListStillWorks() {
        k8s.objects.remove(CANDIDATES);
        ClusterAggregate waiting = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        cluster("203.0.113.4", ClusterStatus.ACTIVE, "MANAGED");
        scheduler.sync();
        assertThat(list()).contains("203.0.113.4:30901");
        assertThat(scheduler.needsAdmin(waiting)).isFalse(); // may be a short interruption
        org.springframework.test.util.ReflectionTestUtils.setField(scheduler, "checksFailSince", java.time.Instant.now().minusSeconds(400));
        scheduler.sync();
        assertThat(scheduler.needsAdmin(waiting)).isTrue();
        assertThat(scheduler.state().checks()).isFalse();
        assertThat(scheduler.state().checkError()).contains("thanos-checker-sd").contains("Ansible");
        assertThat(status(waiting)).isEqualTo(State.WAITING_APPROVAL);
    }

    @Test
    void anAddressChangedDuringTheCheckIsNotApproved() {
        ClusterAggregate cluster = cluster("203.0.113.1", ClusterStatus.ACTIVE, "BYOC");
        ClusterAggregate fresh = new ClusterAggregate();
        fresh.setId(cluster.getId());
        fresh.setMetricsHost("203.0.113.99");
        when(repository.findById(any())).thenReturn(java.util.Optional.of(fresh));
        answers("thanos-checker", Map.of("203.0.113.1:30901", ids(cluster.getId())));
        scheduler.sync();
        assertThat(fresh.metricsApproved()).isFalse();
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
        assertThat(k8s.writes).allMatch(write -> write.endsWith("configmaps/thanos-querier-sd-clients") || write.endsWith("configmaps/thanos-checker-sd"));
    }

    @Test
    void aFailureKeepsTheListAndIsExplained() {
        cluster("203.0.113.1", ClusterStatus.ACTIVE, "MANAGED");
        scheduler.sync();
        when(repository.findAll()).thenThrow(new IllegalStateException("database is down"));
        scheduler.sync();
        assertThat(list()).contains("203.0.113.1:30901");
        org.mockito.Mockito.reset(repository);
        remember();
        assertThat(scheduler.state().error()).contains("database is down");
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
        k8s.services.clear();
        k8s.proxied = "{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":[1798390233.8,\"1798390229.8\"]}]}}";
        var status = new CentralMetricsStatusAdapter(properties, central).check(cluster);
        assertThat(status.state()).isEqualTo(State.RECEIVING);
        assertThat(status.lastSeenSecondsAgo()).isEqualTo(4);
    }

    @Test
    void theLoginInTheHomeFolderIsFoundAndMayBeMissing(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        String before = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            // Resolved the way Spring resolves the real line in the .yml
            String line = java.nio.file.Files.readAllLines(java.nio.file.Path.of("../../../config-repo/a8s-cluster/a8s-cluster.yml")).stream()
                    .filter(one -> one.contains("central-monitoring-kubeconfig-path:")).findFirst().orElseThrow();
            var environment = new org.springframework.mock.env.MockEnvironment().withProperty("user.home", home.toString());
            properties.setCentralMonitoringKubeconfigPath(environment.resolveRequiredPlaceholders(line.substring(line.indexOf(':') + 1).trim()));
            CentralMonitoring real = new CentralMonitoring(properties);
            assertThat(real.isConfigured()).isFalse();

            java.nio.file.Files.createDirectories(home.resolve(".kube"));
            java.nio.file.Files.writeString(home.resolve(".kube/a8s-central.kubeconfig"), "x");
            assertThat(real.isConfigured()).isTrue(); // without a restart

            environment.setProperty("CENTRAL_MONITORING_KUBECONFIG_PATH", home.resolve("typo").toString());
            properties.setCentralMonitoringKubeconfigPath(environment.resolveRequiredPlaceholders("${CENTRAL_MONITORING_KUBECONFIG_PATH:}"));
            assertThat(real.isConfigured()).isTrue(); // so that the mistake is shown
        } finally {
            System.setProperty("user.home", before);
        }
    }

    @Test
    void aMissingLoginFileIsExplained() {
        properties.setCentralMonitoringKubeconfigPath("does-not-exist.kubeconfig");
        CentralTargetsScheduler real = new CentralTargetsScheduler(repository, new CentralMonitoring(properties), owners);
        real.sync();
        assertThat(real.state().error()).contains("cannot be read").contains("does-not-exist.kubeconfig");
    }
}

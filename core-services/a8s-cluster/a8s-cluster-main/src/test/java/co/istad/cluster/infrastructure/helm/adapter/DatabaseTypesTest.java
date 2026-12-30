package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import com.fasterxml.jackson.databind.JsonNode;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DatabaseTypesTest {

    private static final String POSTGRES = "/clusters.postgresql.cnpg.io";
    private final FakeKubernetes k8s = new FakeKubernetes();

    private void register(String method) {
        var adapter = new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());
        try (KubernetesClient client = new KubernetesClientBuilder()
                .withConfig(new ConfigBuilder(Config.empty()).withMasterUrl("https://kubernetes.default.svc").withHttp2Disable(true).build())
                .withHttpClientFactory(new AgentProxyHttpClientFactory(UUID.randomUUID(), k8s)).build()) {
            ReflectionTestUtils.invokeMethod(adapter, method, client);
        }
    }

    private void registeredTheOldWay() {
        k8s.crd("clusters", "postgresql.cnpg.io", "Cluster", "fabric8");
        k8s.get(POSTGRES).withObjectProperty("spec").put("scope", "Cluster");
        k8s.get(POSTGRES).withObjectProperty("status").putArray("conditions").addObject().put("type", "Established").put("status", "True");
        k8s.deployment("cnpg-system", "cnpg-controller-manager", "fabric8");
    }

    @Test
    void theCassandraOperatorsGetWhatTheyNeedToWork() {
        var adapter = new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());
        try (KubernetesClient client = new KubernetesClientBuilder()
                .withConfig(new ConfigBuilder(Config.empty()).withMasterUrl("https://kubernetes.default.svc").withHttp2Disable(true).build())
                .withHttpClientFactory(new AgentProxyHttpClientFactory(UUID.randomUUID(), k8s)).build()) {
            ReflectionTestUtils.invokeMethod(adapter, "deployK8ssandraOperator", client, java.util.Map.of());
        }
        assertThat(k8s.has("/k8ssandratasks.control.k8ssandra.io")).isTrue();
        assertThat(k8s.get("/deployments/k8ssandra-operator").toString()).contains("{\"name\":\"K8SSANDRA_CONTROL_PLANE\",\"value\":\"true\"}");
        String operator = k8s.get("/deployments/cass-operator").toString();
        assertThat(operator).contains("--config=/configs/controller_manager_config.yaml", "\"mountPath\":\"/configs\"", "\"name\":\"cass-operator-config\"");
        assertThat(k8s.get("/configmaps/cass-operator-config").at("/data/controller_manager_config.yaml").asText())
                .contains("imageConfigFile: /configs/image_config.yaml");
        assertThat(k8s.get("/configmaps/cass-operator-config").at("/data/image_config.yaml").asText()).contains("config-builder: ", "system-logger: ");
    }

    private String postgresScope() {
        return k8s.get(POSTGRES).at("/spec/scope").asText();
    }

    @Test
    void onlyCertificateIssuersAreSharedAcrossNamespaces() {
        register("ensureAllDatabaseCrds");
        register("ensureCertManager");
        List<String> shared = k8s.objects.values().stream().filter(o -> "Cluster".equals(o.at("/spec/scope").asText()))
                .map(o -> o.at("/metadata/name")).map(JsonNode::asText).toList();
        assertThat(postgresScope()).isEqualTo("Namespaced");
        assertThat(shared).containsExactly("clusterissuers.cert-manager.io");
    }

    @Test
    void anExistingWrongTypeIsRepairedAndTheOperatorRestarted() {
        registeredTheOldWay();
        register("ensureAllDatabaseCrds");
        assertThat(postgresScope()).isEqualTo("Namespaced");
        assertThat(k8s.has("/deployments/cnpg-controller-manager")).isFalse(); // the bootstrap deploys it again
    }

    @Test
    void aTypeInUseIsNeverRecreated() {
        registeredTheOldWay();
        k8s.add("/apis/postgresql.cnpg.io/v1/clusters/orders", "Cluster", "someone", null);
        register("ensureAllDatabaseCrds");
        assertThat(postgresScope()).isEqualTo("Cluster");
        assertThat(k8s.has("/clusters/orders")).isTrue();
    }

    @Test
    void someoneElsesOperatorIsLeftAlone() {
        registeredTheOldWay();
        k8s.crd("clusters", "postgresql.cnpg.io", "Cluster", "helm");
        k8s.get(POSTGRES).withObjectProperty("spec").put("scope", "Cluster");
        k8s.get(POSTGRES).withObjectProperty("status").putArray("conditions").addObject().put("type", "Established").put("status", "True");
        register("ensureAllDatabaseCrds");
        assertThat(k8s.has("/deployments/cnpg-controller-manager")).isTrue();
    }
}

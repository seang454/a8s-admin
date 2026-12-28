package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PublicAddressesTest {

    private final FakeKubernetes k8s = new FakeKubernetes();
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final Fabric8ClusterBootstrapAdapter adapter =
            new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());

    @BeforeEach
    void aClusterBehindARouter() {
        cluster.setId(UUID.randomUUID());
        cluster.setName("k8s-prod-cluster");
        cluster.setApiServerEndpoint("https://kubernetes.default.svc");
        k8s.namespace("traefik");
        k8s.add("/api/v1/namespaces/traefik/services/traefik", "Service", "helm", "{\"spec\":{\"type\":\"ClusterIP\",\"clusterIP\":\"10.96.0.9\"}}");
        k8s.add("/api/v1/nodes/master01", "Node", "kubelet", "{\"metadata\":{\"annotations\":{\"projectcalico.org/IPv4Address\":\"192.168.1.11/24\"}},"
                + "\"status\":{\"addresses\":[{\"type\":\"InternalIP\",\"address\":\"192.168.1.11\"}]}}");
        k8s.remoteIp = "103.78.129.249";
    }

    @Test
    void theWayInTheOwnerGaveComesBeforeTheWayOut() {
        assertThat(adapter.publicAddresses(cluster)).containsExactly("103.78.129.249");
        cluster.setMetricsHost("103.78.129.232");
        assertThat(adapter.publicAddresses(cluster)).containsExactly("103.78.129.232", "103.78.129.249");
    }

    @Test
    void theClustersOwnAddressesComeFirst() {
        cluster.setMetricsHost("103.78.129.232");
        k8s.add("/api/v1/namespaces/my-ingress/services/lb", "Service", "helm",
                "{\"spec\":{\"type\":\"LoadBalancer\"},\"status\":{\"loadBalancer\":{\"ingress\":[{\"ip\":\"34.1.2.3\"}]}}}");
        k8s.add("/api/v1/nodes/master02", "Node", "kubelet", "{\"metadata\":{\"annotations\":{\"k3s.io/external-ip\":\"34.1.2.5\",\"version\":\"8.8.8.8\"}},"
                + "\"status\":{\"addresses\":[{\"type\":\"ExternalIP\",\"address\":\"34.1.2.4\"}]}}");
        assertThat(adapter.publicAddresses(cluster)).containsExactly("34.1.2.3", "34.1.2.4", "34.1.2.5", "103.78.129.232", "103.78.129.249");
    }

    @Test
    void whatTheClusterDoesNotAnswerIsLeftOut() {
        cluster.setMetricsHost("103.78.129.232");
        k8s.online = false;
        assertThat(adapter.publicAddresses(cluster)).containsExactly("103.78.129.232", "103.78.129.249");
    }
}

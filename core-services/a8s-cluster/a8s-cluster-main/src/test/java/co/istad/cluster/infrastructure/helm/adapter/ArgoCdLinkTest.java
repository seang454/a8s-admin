package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ArgoCdPortForwardInfo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArgoCdLinkTest {

    private final FakeKubernetes k8s = new FakeKubernetes();
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final Fabric8ClusterBootstrapAdapter adapter =
            new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());

    @BeforeEach
    void setUp() {
        cluster.setId(UUID.randomUUID());
        cluster.setName("owner");
    }

    @AfterEach
    void stop() {
        adapter.stopArgoCdPortForward(cluster.getId());
    }

    @ParameterizedTest
    @CsvSource({"https:argocd-server:443, 443", "http:argocd-server:80, 80", "http:argocd-server:443, 443"})
    void opensArgoCdHoweverItsOwnerSetItUp(String address, int port) throws Exception {
        k8s.argoCd = address;
        ArgoCdPortForwardInfo link = adapter.startArgoCdPortForward(cluster);

        HttpResponse<String> page = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(link.url() + "/applications")).build(), HttpResponse.BodyHandlers.ofString());

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("Argo CD");
        assertThat(link.kubectlCommand()).endsWith(":" + port);
        assertThat(k8s.writes).isEmpty(); // the owner's Argo CD is not touched
    }

    @Test
    void saysSoWhenArgoCdDoesNotAnswerAtAll() {
        assertThatThrownBy(() -> adapter.startArgoCdPortForward(cluster)).hasMessageContaining("did not answer over HTTPS or HTTP");
    }
}

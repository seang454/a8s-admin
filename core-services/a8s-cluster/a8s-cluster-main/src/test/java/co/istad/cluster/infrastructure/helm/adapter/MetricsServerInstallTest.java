package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.StorageProvider;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterCompatibilityReport.ComponentInspectionResult;
import co.istad.cluster.service.dto.ClusterCompatibilityReport.ComponentState;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The real check and the real install; only the manifest is a short local copy instead of the one on GitHub. */
class MetricsServerInstallTest {

    private static final String DEPLOYMENT = "/apis/apps/v1/namespaces/kube-system/deployments/metrics-server";
    private static final String API = "/apis/apiregistration.k8s.io/v1/apiservices/v1beta1.metrics.k8s.io";
    private static final String OPTION = "--kubelet-insecure-tls";

    @TempDir
    Path folder;
    private final FakeKubernetes k8s = new FakeKubernetes();
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final KubernetesClient client = new KubernetesClientBuilder()
            .withConfig(new ConfigBuilder(Config.empty()).withMasterUrl("https://kubernetes.default.svc").withHttp2Disable(true).build())
            .withHttpClientFactory(new AgentProxyHttpClientFactory(UUID.randomUUID(), k8s)).build();
    private final Fabric8ClusterBootstrapAdapter adapter =
            new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());

    @BeforeEach
    void setUp() throws Exception {
        cluster.setId(UUID.randomUUID());
        cluster.setName("managed");
        cluster.setStorageProvider(StorageProvider.LONGHORN);
        k8s.namespace("kube-system");
        Path manifest = folder.resolve("components.yaml");
        Files.writeString(manifest, """
                apiVersion: v1
                kind: ServiceAccount
                metadata: {name: metrics-server, namespace: kube-system}
                ---
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: metrics-server, namespace: kube-system}
                spec:
                  selector: {matchLabels: {k8s-app: metrics-server}}
                  template:
                    metadata: {labels: {k8s-app: metrics-server}}
                    spec:
                      containers:
                        - name: metrics-server
                          image: registry.k8s.io/metrics-server/metrics-server:v0.9.2
                          args: [--secure-port=10250, --kubelet-use-node-status-port]
                """);
        adapter.metricsServerManifest = manifest.toUri().toString();
    }

    private void existing(String manager, String args) {
        k8s.add(DEPLOYMENT, "Deployment", manager,
                "{\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"name\":\"metrics-server\",\"image\":\"m:1\",\"args\":[" + args + "]}]}}}}");
        k8s.add(API, "APIService", manager, null);
    }

    private ComponentInspectionResult inspected() {
        return adapter.inspectCompatibility(cluster).components().stream()
                .filter(component -> component.componentName().equals("MetricsServer")).findFirst().orElseThrow();
    }

    private String args() {
        return k8s.objects.get(DEPLOYMENT).at("/spec/template/spec/containers/0/args").toString();
    }

    private long writes() {
        return k8s.writes.stream().filter(write -> write.endsWith("/deployments/metrics-server")).count();
    }

    /** What the setup does with this one tool; OwnerToolsTest runs all of it. */
    private void bootstrap() {
        if (inspected().state() == ComponentState.MISSING) adapter.ensureMetricsServer(client);
    }

    @Test
    void aNewOneGetsTheOptionInOneStep() {
        bootstrap();
        assertThat(args()).contains("--secure-port=10250", OPTION);
        assertThat(k8s.has("/serviceaccounts/metrics-server")).isTrue();
        assertThat(writes()).isEqualTo(1); // a second step is what got lost before
    }

    @Test
    void bootstrappingAgainRepairsOneWithoutTheOption() {
        existing("fabric8", "\"--secure-port=10250\"");
        assertThat(inspected().message()).contains("repair");
        bootstrap();
        assertThat(args()).contains(OPTION);

        long before = writes();
        assertThat(inspected().message()).contains("already installed");
        bootstrap();
        assertThat(writes()).isEqualTo(before); // nothing left to repair
    }

    @Test
    void theOwnersOwnIsLeftAlone() {
        existing("helm", "\"--secure-port=10250\"");
        String before = args();
        bootstrap();
        assertThat(args()).isEqualTo(before);
        assertThat(writes()).isZero();
    }

    @Test
    void aLeftoverApiWithoutItsServerIsInstalledAgain() {
        k8s.add(API, "APIService", "fabric8", null);
        bootstrap();
        assertThat(args()).contains(OPTION);
    }
}

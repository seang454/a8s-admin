package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ArgoCdAgentStatusInfo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClusterBridgeTest {

    private static final String AGENT = "/apis/apps/v1/namespaces/argocd/deployments/argocd-agent";

    /** What the test pod finds out; null when it never gets to run. */
    private String road;
    private final FakeKubernetes k8s = new FakeKubernetes() {
        @Override
        public K8sApiResponse sendApiRequest(UUID id, String method, String path, String body, String contentType) {
            K8sApiResponse response = super.sendApiRequest(id, method, path, body, contentType);
            if (method.equals("POST") && path.contains("/pods") && road != null) {
                get("/pods/a8s-road-test").withObjectProperty("status").putArray("containerStatuses").addObject()
                        .withObjectProperty("state").withObjectProperty("terminated").put("exitCode", 0).put("message", road + "\n");
            }
            if (method.equals("PATCH") && path.contains("/services/bridge")) {
                get("/services/bridge").withObjectProperty("spec").put("clusterIP", "10.233.1.2");
            }
            if (method.equals("PATCH") && path.contains("/deployments/bridge")) {
                get("/deployments/bridge").withObjectProperty("status").put("readyReplicas", 2);
            }
            return response;
        }
    };
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final Fabric8ClusterBootstrapAdapter adapter =
            new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());
    private final ClusterBridge bridge = bridge("argocd-bridge.example.com");
    private KubernetesClient client;

    private static ClusterBridge bridge(String tunnelName) {
        return new ClusterBridge(new ClusterBridge.Addresses("argocd.example.com", 30843, "harbor.example.com",
                tunnelName, "harbor-bridge.example.com"), "cloudflared:1", "busybox:1", Duration.ofMillis(200), Duration.ofMillis(5));
    }

    @BeforeEach
    void setUp() {
        cluster.setId(UUID.randomUUID());
        cluster.setName("client");
        cluster.setConnectionMode("AGENT");
        k8s.namespace("a8s-system");
        k8s.namespace("argocd");
        client = ReflectionTestUtils.invokeMethod(adapter, "getClient", cluster);
    }

    @ParameterizedTest
    @CsvSource({
            "AUTO, argocd=open harbor=open, false",
            "AUTO, argocd=blocked harbor=open, true",
            "AUTO, argocd=open harbor=blocked, true",
            "AUTO, argocd=blocked harbor=blocked, true",
            "ON, argocd=open harbor=open, true",
            "OFF, argocd=blocked harbor=blocked, false"})
    void usesTheBridgeOnlyWhereItIsNeededOrChosen(String choice, String found, boolean expected) {
        road = found;
        assertThat(bridge.isNeeded(client, choice)).isEqualTo(expected);
        assertThat(k8s.has("/pods/a8s-road-test")).isFalse(); // the test leaves nothing behind
    }

    @Test
    void keepsTheCurrentWayWhenTheTestCannotRun() {
        assertThat(bridge.isNeeded(client, "AUTO")).isFalse();
        bridge.install(client);
        assertThat(bridge.isNeeded(client, "AUTO")).isTrue();
    }

    @Test
    void isNeverUsedWithoutATunnel() {
        assertThat(bridge(" ").isNeeded(client, "ON")).isFalse();
    }

    @Test
    void installsBothEndsOfTheBridgeAndTheNameOnEveryMachine() {
        assertThat(bridge.install(client)).isEqualTo("10.233.1.2");

        String containers = k8s.get("/deployments/bridge").at("/spec/template/spec/containers").toString();
        assertThat(containers).contains("argocd-bridge.example.com", "0.0.0.0:30843", "harbor-bridge.example.com", "0.0.0.0:8443");
        JsonNode machine = k8s.get("/daemonsets/machine-names").at("/spec/template/spec");
        assertThat(machine.at("/containers/0/env/0/value").asText()).isEqualTo("10.233.1.2 harbor.example.com # a8s-bridge");
        assertThat(machine.at("/tolerations/0/operator").asText()).isEqualTo("Exists");
        assertThat(machine.at("/volumes/0/hostPath/path").asText()).isEqualTo("/etc/hosts");

        bridge.remove(client);
        assertThat(k8s.objects.keySet()).noneMatch(path -> path.contains("/namespaces/a8s-bridge/"));
        assertThat(bridge.isNeeded(client, "AUTO")).isFalse();
    }

    @Test
    void aMachineThatIsDownDoesNotBlockTheRemoval() {
        bridge.install(client);
        k8s.add("/api/v1/namespaces/a8s-bridge/pods/never-started", "Pod", "someone", "{\"status\":{\"phase\":\"Pending\"}}");
        k8s.add("/api/v1/namespaces/a8s-bridge/pods/running", "Pod", "someone", "{\"status\":{\"phase\":\"Running\"}}");
        bridge.remove(client);
        assertThat(k8s.has("/pods/never-started")).isFalse();
        assertThat(k8s.has("/pods/running")).isTrue(); // it still has to clean up /etc/hosts
    }

    @Test
    void waitsForAnOldBridgeThatIsStillBeingRemoved() {
        k8s.add("/api/v1/namespaces/a8s-bridge", "Namespace", "fabric8", "{\"metadata\":{\"deletionTimestamp\":\"2026-12-29T14:00:00Z\"}}");
        assertThatThrownBy(() -> bridge.install(client)).hasMessageContaining("still being removed");
    }

    @Test
    void leavesABridgeSomebodySetUpByHand() {
        k8s.namespace("a8s-bridge");
        k8s.deployment("a8s-bridge", "bridge", "kubectl");
        bridge.remove(client);
        assertThat(k8s.has("/deployments/bridge")).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"on, ON", "' auto ', AUTO", "'', AUTO", "OFF, OFF"})
    void readsTheChoice(String text, String expected) {
        assertThat(ClusterBridge.choice(text)).isEqualTo(expected);
        assertThat(ClusterBridge.choice(null)).isEqualTo("AUTO");
        assertThat(ClusterBridge.choice("maybe")).isNull();
    }

    // ---- the status people see ----

    private ArgoCdAgentStatusInfo status(int ready, int observed, Instant started, boolean bridged) {
        k8s.add(AGENT, "Deployment", "fabric8", """
                {"spec":{"template":{"metadata":{"annotations":{"a8s.istad.co/restarted-at":"%s"}},
                "spec":{%s"containers":[{"name":"argocd-agent","readinessProbe":{"periodSeconds":5}}]}}},
                "status":{"readyReplicas":%d,"observedGeneration":%d}}""".formatted(started,
                bridged ? "\"hostAliases\":[{\"ip\":\"10.233.1.2\",\"hostnames\":[\"argocd.example.com\"]}]," : "", ready, observed));
        ((ObjectNode) k8s.get("/deployments/argocd-agent").get("metadata")).put("generation", 2);
        return adapter.getArgoCdAgentStatus(cluster);
    }

    @Test
    void saysConnectedOnlyWhenTheAgentReachedArgoCd() {
        Instant longAgo = Instant.now().minusSeconds(600);
        assertThat(status(1, 2, longAgo, true)).returns("CONNECTED", ArgoCdAgentStatusInfo::status)
                .returns("BRIDGE", ArgoCdAgentStatusInfo::route).returns("AUTO", ArgoCdAgentStatusInfo::bridgeMode);
        assertThat(status(1, 2, longAgo, false).route()).isEqualTo("DIRECT");
        assertThat(status(1, 1, Instant.now(), true).status()).isEqualTo("CONNECTING"); // still about the pod before
        assertThat(status(0, 2, Instant.now(), false).status()).isEqualTo("CONNECTING");
        assertThat(status(0, 2, longAgo, false)).returns("FAILED", ArgoCdAgentStatusInfo::status)
                .satisfies(info -> assertThat(info.message()).contains("cannot reach Argo CD directly"));
    }

    @Test
    void anAgentFromAnOlderVersionIsAskedItself() {
        k8s.add(AGENT, "Deployment", "fabric8", """
                {"spec":{"template":{"metadata":{},"spec":{"containers":[{"name":"argocd-agent"}]}}},"status":{"readyReplicas":1}}""");
        assertThat(adapter.getArgoCdAgentStatus(cluster).status()).isEqualTo("FAILED"); // running, but nothing says it is connected
    }
}

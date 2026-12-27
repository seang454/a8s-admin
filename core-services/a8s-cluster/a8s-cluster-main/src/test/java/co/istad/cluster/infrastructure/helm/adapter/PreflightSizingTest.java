package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterPreflightReport;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PreflightSizingTest {

    private final FakeKubernetes k8s = new FakeKubernetes();

    private void node(String name, String cpu, String memory, boolean controlPlane) {
        k8s.add("/api/v1/nodes/" + name, "Node", null, "{\"spec\":{" + (controlPlane
                ? "\"taints\":[{\"key\":\"node-role.kubernetes.io/control-plane\",\"effect\":\"NoSchedule\"}]" : "")
                + "},\"status\":{\"allocatable\":{\"cpu\":\"" + cpu + "\",\"memory\":\"" + memory + "\"}}}");
    }

    private void pod(String name, String node, String cpu, String memory) {
        k8s.add("/api/v1/namespaces/default/pods/" + name, "Pod", null, "{\"spec\":{\"nodeName\":\"" + node
                + "\",\"containers\":[{\"name\":\"c\",\"resources\":{\"requests\":{\"cpu\":\"" + cpu + "\",\"memory\":\"" + memory
                + "\"}}}]},\"status\":{\"phase\":\"Running\"}}");
    }

    private ClusterPreflightReport check() {
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setName("test");
        return new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties())
                .runPreflightSizing(cluster);
    }

    @Test
    void unitsAreReadTheWayKubernetesWritesThem() {
        node("a", "1930m", "6291456Ki", false); // 6 GiB
        node("b", "2", "8Gi", false);
        node("c", "1500m", "4294967296", false); // 4 GiB in bytes
        pod("p1", "a", "430m", "512Mi");
        pod("p2", "b", "1", "1Gi");

        ClusterPreflightReport report = check();

        assertThat(report.availableCpuMillis()).isEqualTo(4000);
        assertThat(report.availableMemMiB()).isEqualTo(16896);
        assertThat(report.summary()).isEqualTo("Schedulable Nodes: 3 | Available CPU: 4.0 cores | Available RAM: 16.5 GiB | Fit: YES");
    }

    @Test
    void controlPlanePodsDoNotCountAgainstTheOtherNodes() {
        node("control", "4", "8Gi", true);
        node("worker", "3", "6Gi", false);
        pod("kube-apiserver", "control", "2", "4Gi");

        ClusterPreflightReport report = check();

        assertThat(report.schedulableNodes()).isEqualTo(1);
        assertThat(report.availableCpuMillis()).isEqualTo(3000);
        assertThat(report.hasSufficientCapacity()).isTrue();
    }

    @Test
    void aSmallClusterIsToldWhatIsNeeded() {
        node("tiny", "1", "2Gi", false);
        assertThat(check().summary()).endsWith("Fit: NO (A8S needs 2.0 cores and 4.0 GiB free)");
    }
}

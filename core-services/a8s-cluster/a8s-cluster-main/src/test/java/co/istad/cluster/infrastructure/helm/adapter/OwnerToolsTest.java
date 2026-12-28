package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.StorageProvider;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterCompatibilityReport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the whole bootstrap on a cluster whose owner already set up their own tools. */
class OwnerToolsTest {

    private static final List<String> OWNER_NAMESPACES = List.of("traefik", "longhorn-system", "cert-manager", "argocd", "weather");
    private final FakeKubernetes k8s = new FakeKubernetes();
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final Fabric8ClusterBootstrapAdapter adapter =
            new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());

    private void workload(String kind, String namespace, String name, String manager, String image, String extra) {
        k8s.add("/apis/apps/v1/namespaces/" + namespace + "/" + kind.toLowerCase() + "s/" + name, kind, manager,
                "{\"spec\":{\"template\":{\"spec\":{\"containers\":[{\"name\":\"c\",\"image\":\"" + image + "\"" + extra + "}]}}}}");
    }

    @BeforeEach
    void anOwnersCluster() {
        cluster.setId(UUID.randomUUID());
        cluster.setName("k8s-prod-cluster");
        cluster.setStorageProvider(StorageProvider.LONGHORN);
        OWNER_NAMESPACES.forEach(k8s::namespace);
        k8s.namespace("a8s-system");
        workload("DaemonSet", "traefik", "traefik", "helm", "docker.io/traefik:v3.3.1", ",\"ports\":[{\"containerPort\":8000,\"hostPort\":80}]");
        workload("DaemonSet", "longhorn-system", "longhorn-manager", "helm", "longhornio/longhorn-manager:v1.8.0", "");
        workload("Deployment", "cert-manager", "cert-manager", "helm", "quay.io/jetstack/cert-manager-controller:v1.16.0", "");
        workload("Deployment", "argocd", "argocd-server", "kubectl-client-side-apply", "quay.io/argoproj/argocd:v2.14.0", "");
        workload("Deployment", "argocd", "argocd-repo-server", "kubectl-client-side-apply", "quay.io/argoproj/argocd:v2.14.0", "");
        workload("Deployment", "kube-system", "metrics-server", "kubectl-client-side-apply", "registry.k8s.io/metrics-server/metrics-server:v0.7.2", "");
        workload("Deployment", "weather", "cambodia-weather-backend", "kubectl-client-side-apply", "weather:1",
                ",\"ports\":[{\"containerPort\":8080}]");
        workload("StatefulSet", "weather", "cambodia-weather-postgres", "kubectl-client-side-apply", "postgres:16", "");
        k8s.add("/apis/apps/v1/namespaces/kube-system/daemonsets/calico-node", "DaemonSet", "kubectl-client-side-apply",
                "{\"spec\":{\"template\":{\"spec\":{\"hostNetwork\":true,\"containers\":[{\"name\":\"c\",\"ports\":[{\"name\":\"x\"}]}]}}}}");
        k8s.add("/apis/apps/v1/namespaces/weather/deployments/empty", "Deployment", "kubectl-client-side-apply", null);
        k8s.crd("applications", "argoproj.io", "Application", "kubectl-client-side-apply");
        k8s.crd("certificates", "cert-manager.io", "Certificate", "helm");
        k8s.add("/apis/networking.k8s.io/v1/ingressclasses/traefik", "IngressClass", "helm", null);
        k8s.add("/apis/storage.k8s.io/v1/storageclasses/longhorn", "StorageClass", "helm",
                "{\"metadata\":{\"annotations\":{\"storageclass.kubernetes.io/is-default-class\":\"true\"}}}");
    }

    private boolean bootstrap() {
        return adapter.executeIdempotentBootstrap(cluster, adapter.inspectCompatibility(cluster));
    }

    private Map<String, String> ownersObjects() {
        Map<String, String> objects = new TreeMap<>();
        k8s.objects.forEach((path, object) -> {
            if (OWNER_NAMESPACES.stream().anyMatch(ns -> path.contains("/namespaces/" + ns)) || path.endsWith("/metrics-server")
                    || path.endsWith("classes/traefik") || path.endsWith("classes/longhorn")) {
                objects.put(path, object.toString());
            }
        });
        return objects;
    }

    @Test
    void theOwnersToolsAreUsedAndNotTouched() {
        Map<String, String> before = ownersObjects();

        assertThat(bootstrap()).isTrue();

        assertThat(ownersObjects()).isEqualTo(before);
        assertThat(k8s.helm).isEmpty();
        assertThat(k8s.has("/daemonsets/traefik-ingress")).isFalse();
        // What the owner did not have is still installed
        assertThat(k8s.has("/cnpg-system/deployments/cnpg-controller-manager")).isTrue();
        assertThat(k8s.has("/databases/deployments/redis-operator")).isTrue();
        assertThat(k8s.has("/a8s-system/statefulsets/prometheus-server")).isTrue();
    }

    @Test
    void theWholeSetupRepairsA8sOwnMetricsServer(@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder) throws Exception {
        String path = "/apis/apps/v1/namespaces/kube-system/deployments/metrics-server";
        k8s.objects.remove(path);
        workload("Deployment", "kube-system", "metrics-server", "fabric8", "registry.k8s.io/metrics-server/metrics-server:v0.7.2", "");
        java.nio.file.Path manifest = folder.resolve("components.yaml");
        java.nio.file.Files.writeString(manifest, """
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: metrics-server, namespace: kube-system}
                spec: {template: {spec: {containers: [{name: metrics-server, image: m, args: [--secure-port=10250]}]}}}
                """);
        adapter.metricsServerManifest = manifest.toUri().toString();
        assertThat(bootstrap()).isTrue();
        assertThat(k8s.objects.get(path).at("/spec/template/spec/containers/0/args").toString()).contains("--kubelet-insecure-tls");
    }

    @Test
    void theSetupLogSaysWhoseToolsAreUsed() {
        assertThat(adapter.inspectCompatibility(cluster).components())
                .filteredOn(c -> c.message().contains("The owner already runs it"))
                .extracting(ClusterCompatibilityReport.ComponentInspectionResult::componentName)
                .containsExactlyInAnyOrder("IngressController", "Longhorn", "CertManager");
    }

    @Test
    void a8sRemovesItsOwnTraefikOnlyWhenItNeverStarted() {
        workload("DaemonSet", "a8s-system", "traefik-ingress", "fabric8", "traefik:v3.1.0", "");
        bootstrap();
        assertThat(k8s.has("/daemonsets/traefik-ingress")).isFalse();
        assertThat(k8s.has("/namespaces/traefik/daemonsets/traefik")).isTrue();
    }

    @Test
    void anOperatorUnderAnotherNameIsFoundToo() {
        k8s.namespace("my-databases");
        workload("Deployment", "my-databases", "pg", "helm", "registry.local/mirror/cloudnative-pg:1.24.0@sha256:abc", "");
        k8s.crd("clusters", "postgresql.cnpg.io", "Cluster", "helm");
        bootstrap();
        assertThat(k8s.has("/deployments/cnpg-controller-manager")).isFalse();
        assertThat(k8s.get("/configmaps/a8s-installed-tools").at("/data/tool.postgres-operator").asText()).isEqualTo("existing");
    }

    @Test
    void anotherWebServerOnPort80AlsoKeepsTraefikOut() {
        k8s.objects.remove("/apis/apps/v1/namespaces/traefik/daemonsets/traefik");
        k8s.namespace("ingress-nginx");
        workload("DaemonSet", "ingress-nginx", "controller", "helm", "registry.k8s.io/ingress-nginx/controller:v1.12.0",
                ",\"ports\":[{\"containerPort\":80,\"hostPort\":80}]");
        assertThat(adapter.inspectCompatibility(cluster).components())
                .anyMatch(c -> c.message().contains("ingress-nginx/controller already uses ports 80 and 443"));
        bootstrap();
        assertThat(k8s.has("/daemonsets/traefik-ingress")).isFalse();
    }

    @Test
    void nothingIsInstalledWhenTheClusterCannotBeChecked() {
        k8s.failing.put("/apis/apps/v1/daemonsets", new int[]{500, 1000});
        assertThat(adapter.executeIdempotentBootstrap(cluster, null)).isFalse();
        assertThat(k8s.writes).isEmpty();
    }
}

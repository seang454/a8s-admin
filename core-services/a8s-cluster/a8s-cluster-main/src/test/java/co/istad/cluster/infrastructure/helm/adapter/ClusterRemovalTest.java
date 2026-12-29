package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterCleanupResult;
import co.istad.cluster.service.dto.ClusterRemovalPlan;
import co.istad.cluster.service.exception.ClusterRemovalBlockedException;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClusterRemovalTest {

    private static final String WORKSPACE = "ws-shop-a1b2c3";
    private final FakeKubernetes k8s = new FakeKubernetes();
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final ClusterToolCleaner cleaner = new ClusterToolCleaner(Duration.ofMillis(200), Duration.ofMillis(20));
    private KubernetesClient client;

    @BeforeEach
    void connect() {
        cluster.setId(UUID.randomUUID());
        cluster.setName("test");
        client = new KubernetesClientBuilder()
                .withConfig(new ConfigBuilder(Config.empty()).withMasterUrl("https://kubernetes.default.svc").withHttp2Disable(true).build())
                .withHttpClientFactory(new AgentProxyHttpClientFactory(cluster.getId(), k8s)).build();
        k8s.namespace("kube-system");
        k8s.namespace("a8s-system");
        k8s.deployment("a8s-system", "a8s-agent", "kubectl-client-side-apply");
        k8s.role("a8s-agent-cluster-admin", "kubectl-client-side-apply");
    }

    @AfterEach
    void close() {
        client.close();
    }

    /** What the bootstrap leaves behind, applied by A8S. */
    private void installTools() {
        for (String ns : List.of("databases", "cnpg-system", "monitoring", "cert-manager", "longhorn-system")) k8s.namespace(ns);
        k8s.add("/api/v1/namespaces/a8s-system/configmaps/a8s-cluster-identity", "ConfigMap", "fabric8",
                "{\"data\":{\"CLUSTER_ID\":\"" + cluster.getId() + "\"}}");
        k8s.deployment("a8s-system", "kube-state-metrics", "fabric8");
        k8s.add("/apis/apps/v1/namespaces/a8s-system/daemonsets/traefik-ingress", "DaemonSet", "fabric8", null);
        k8s.add("/apis/networking.k8s.io/v1/ingressclasses/traefik", "IngressClass", "fabric8", null);
        k8s.role("traefik-ingress-controller", "fabric8");
        k8s.crd("ingressroutes", "traefik.io", "IngressRoute", "fabric8");
        k8s.deployment("cnpg-system", "cnpg-controller-manager", "fabric8");
        k8s.role("cnpg-manager", "fabric8");
        k8s.crd("clusters", "postgresql.cnpg.io", "Cluster", "fabric8");
        k8s.deployment("databases", "redis-operator", "fabric8");
        k8s.role("redis-operator", "fabric8");
        k8s.crd("redises", "redis.redis.opstreelabs.in", "Redis", "fabric8");
        k8s.deployment("cert-manager", "cert-manager", "fabric8");
        k8s.role("cert-manager", "fabric8");
        k8s.crd("certificates", "cert-manager.io", "Certificate", "fabric8");
        k8s.add("/apis/storage.k8s.io/v1/storageclasses/longhorn", "StorageClass", "helm", null);
        k8s.crd("volumes", "longhorn.io", "Volume", "helm");
    }

    private void installMetricsServer(String manager) {
        k8s.deployment("kube-system", "metrics-server", manager);
        k8s.role("system:metrics-server", manager);
        k8s.add("/apis/apiregistration.k8s.io/v1/apiservices/v1beta1.metrics.k8s.io", "APIService", manager, null);
    }

    private void volume(String namespace, String claim) {
        k8s.add("/api/v1/persistentvolumes/pv-" + claim, "PersistentVolume", "csi-provisioner",
                "{\"spec\":{\"csi\":{\"driver\":\"driver.longhorn.io\"},\"claimRef\":{\"namespace\":\"" + namespace + "\",\"name\":\"" + claim + "\"}}}");
    }

    private ClusterCleanupResult clean(String... confirmed) {
        return cleaner.clean(client, cluster, Set.of(confirmed),
                (release, ns, timeout) -> k8s.executeHelmCommand(null, "UNINSTALL", release, ns, null, null, null, null, timeout),
                () -> null, line -> { });
    }

    private static List<String> keys(List<ClusterRemovalPlan.ToolItem> items) {
        return items.stream().map(ClusterRemovalPlan.ToolItem::key).toList();
    }

    @Test
    void everythingA8sInstalledGoesIncludingItsResourceTypes() {
        cleaner.recordBeforeInstall(client);
        installTools();
        installMetricsServer("fabric8");
        k8s.namespace(WORKSPACE);

        ClusterCleanupResult result = clean();

        assertThat(result.leftovers()).isEmpty();
        assertThat(k8s.helm).containsExactly("UNINSTALL longhorn");
        // The agent's permissions belong to its namespace now, so Kubernetes deletes them with it.
        assertThat(k8s.get("/clusterrolebindings/a8s-agent-cluster-admin").at("/metadata/ownerReferences/0/name").asText()).isEqualTo("a8s-system");
        assertThat(k8s.objects.keySet()).containsExactlyInAnyOrder(
                "/api/v1/namespaces/kube-system",
                "/apis/rbac.authorization.k8s.io/v1/clusterroles/a8s-agent-cluster-admin",
                "/apis/rbac.authorization.k8s.io/v1/clusterrolebindings/a8s-agent-cluster-admin");
    }

    @Test
    void toolsThatWereThereBeforeStay() {
        installMetricsServer("kubectl-client-side-apply");
        k8s.namespace("cert-manager");
        k8s.deployment("cert-manager", "cert-manager", "helm");
        k8s.crd("certificates", "cert-manager.io", "Certificate", "helm");
        k8s.namespace("monitoring");
        k8s.add("/apis/storage.k8s.io/v1/storageclasses/fast", "StorageClass", "helm",
                "{\"metadata\":{\"annotations\":{\"storageclass.kubernetes.io/is-default-class\":\"true\"}}}");
        cleaner.recordBeforeInstall(client);
        ObjectHolder.setDefault(k8s, "fast", "false");
        k8s.namespace("cnpg-system");
        k8s.deployment("cnpg-system", "cnpg-controller-manager", "fabric8");

        ClusterCleanupResult result = clean();

        assertThat(result.leftovers()).isEmpty();
        assertThat(k8s.has("/namespaces/cnpg-system")).isFalse();
        assertThat(k8s.has("/deployments/metrics-server")).isTrue();
        assertThat(k8s.has("/deployments/cert-manager")).isTrue();
        assertThat(k8s.has("/certificates.cert-manager.io")).isTrue();
        assertThat(k8s.has("/namespaces/monitoring")).isTrue();
        assertThat(k8s.get("/storageclasses/fast").at("/metadata/annotations/storageclass.kubernetes.io~1is-default-class").asText()).isEqualTo("true");
        assertThat(result.kept()).anyMatch(item -> item.startsWith("cert-manager: It was not installed by A8S"));
    }

    @Test
    void nothingIsTouchedWhileProjectsOrDatabasesAreThere() {
        installTools();
        k8s.namespace(WORKSPACE);
        k8s.deployment(WORKSPACE, "shop-api", "argocd-controller");
        k8s.add("/apis/postgresql.cnpg.io/v1/namespaces/" + WORKSPACE + "/clusters/orders", "Cluster", "argocd-controller", null);
        k8s.add("/api/v1/namespaces/" + WORKSPACE + "/persistentvolumeclaims/orders-1", "PersistentVolumeClaim", "kube-controller-manager", null);

        ClusterRemovalPlan plan = cleaner.plan(client, cluster);

        assertThat(plan.canRemove()).isFalse();
        assertThat(plan.stillRunning()).extracting(i -> i.kind() + " " + i.name())
                .containsExactlyInAnyOrder("App shop-api", "Stored data orders-1", "PostgreSQL database orders");
        assertThatThrownBy(this::clean).isInstanceOf(ClusterRemovalBlockedException.class);
        assertThat(k8s.writes).isEmpty();
    }

    @Test
    void onOlderClustersToolsOfUnknownOriginNeedConfirmation() {
        installTools(); // no record: bootstrapped before A8S kept one
        assertThat(keys(cleaner.plan(client, cluster).needsConfirmation())).containsExactly("longhorn");
        assertThat(keys(cleaner.plan(client, cluster).toRemove())).contains("postgres-operator", "redis-operator", "cert-manager", "a8s");

        ClusterCleanupResult kept = clean();
        assertThat(kept.leftovers()).isEmpty();
        assertThat(k8s.has("/namespaces/longhorn-system")).isTrue();
        assertThat(k8s.helm).isEmpty();
    }

    @Test
    void confirmedToolsGo() {
        installTools();
        assertThat(clean("longhorn").leftovers()).isEmpty();
        assertThat(k8s.has("/namespaces/longhorn-system")).isFalse();
        assertThat(k8s.has("/volumes.longhorn.io")).isFalse();
    }

    @Test
    void storageThatStillHoldsDataStaysEvenWhenConfirmed() {
        installTools();
        volume("my-own-app", "photos");

        ClusterCleanupResult result = clean("longhorn");

        assertThat(k8s.has("/namespaces/longhorn-system")).isTrue();
        assertThat(k8s.helm).isEmpty();
        assertThat(result.kept()).contains("Longhorn storage: Still used by my-own-app/photos.");
    }

    @Test
    void aNamespaceWithSomeoneElsesAppStays() {
        installTools();
        k8s.deployment("monitoring", "my-grafana", "helm");
        clean();
        assertThat(k8s.has("/deployments/my-grafana")).isTrue();
    }

    @Test
    void theAgentStaysWhenSomethingIsLeftSoItCanBeTriedAgain() {
        installTools();
        k8s.undeletable.add("/namespaces/cert-manager");

        assertThat(clean().leftovers()).contains("namespace cert-manager");
        assertThat(k8s.has("/deployments/a8s-agent")).isTrue();

        k8s.undeletable.clear();
        assertThat(clean().leftovers()).isEmpty();
        assertThat(k8s.has("/namespaces/cert-manager")).isFalse();
        assertThat(k8s.has("/deployments/a8s-agent")).isFalse();
    }

    @Test
    void aRetryAlsoRemovesResourceTypesWhoseToolIsAlreadyGone() {
        cleaner.recordBeforeInstall(client);
        installTools();
        k8s.undeletable.add("/certificates.cert-manager.io");
        assertThat(clean().leftovers()).containsExactly("resource type certificates.cert-manager.io");
        assertThat(k8s.has("/namespaces/cert-manager")).isFalse();

        k8s.undeletable.clear();
        assertThat(clean().leftovers()).isEmpty();
        assertThat(k8s.has("/certificates.cert-manager.io")).isFalse();
    }

    @Test
    void longhornGoesEvenWhenHelmCannotUninstallIt() {
        installTools();
        k8s.helmWorks = false;
        k8s.add("/apis/apps/v1/namespaces/longhorn-system/daemonsets/longhorn-manager", "DaemonSet", "helm", null);
        k8s.add("/apis/longhorn.io/v1/namespaces/longhorn-system/volumes/old", "Volume", "longhorn",
                "{\"metadata\":{\"finalizers\":[\"longhorn.io\"]}}");

        assertThat(cleaner.clean(client, cluster, Set.of("longhorn"),
                (release, ns, timeout) -> { throw new IllegalStateException("release: not found"); },
                () -> null, line -> { }).leftovers()).isEmpty();
        assertThat(k8s.has("/namespaces/longhorn-system")).isFalse();
    }

    @Test
    void theOwnersArgoCdStaysButTheCredentialsCopiedIntoItGo() {
        k8s.namespace("argocd");
        k8s.deployment("argocd", "argocd-server", "helm");
        gitSecret("owners-repo", "someone", "repository");
        cleaner.recordBeforeInstall(client);
        gitSecret("github-repo-creds", "a8s-cluster", "repo-creds");
        gitSecret("shared-repo", "a8s-cluster", "repository");

        ClusterCleanupResult result = clean();

        assertThat(result.leftovers()).isEmpty();
        assertThat(k8s.has("/secrets/github-repo-creds")).isFalse();
        assertThat(k8s.has("/secrets/shared-repo")).isFalse();
        assertThat(k8s.has("/secrets/owners-repo")).isTrue();
        assertThat(k8s.has("/deployments/argocd-server")).isTrue();
    }

    @Test
    void credentialsThatCannotBeDeletedAreReported() {
        k8s.namespace("argocd");
        gitSecret("github-repo-creds", "a8s-cluster", "repo-creds");
        k8s.undeletable.add("/secrets/github-repo-creds");
        assertThat(clean().leftovers()).containsExactly("copied Git credentials github-repo-creds");
    }

    private void gitSecret(String name, String managedBy, String type) {
        k8s.add("/api/v1/namespaces/argocd/secrets/" + name, "Secret", null, "{\"metadata\":{\"labels\":{"
                + "\"a8s.istad.co/managed-by\":\"" + managedBy + "\",\"argocd.argoproj.io/secret-type\":\"" + type + "\"}}}");
    }

    @Test
    void aClusterThatBelongsToAnotherEntryIsLeftAlone() {
        installTools();
        cluster.setId(UUID.randomUUID());
        ClusterRemovalPlan plan = cleaner.plan(client, cluster);
        assertThat(plan.canRemove()).isFalse();
        assertThat(plan.reachable()).isTrue();
        assertThat(k8s.writes).isEmpty();
    }

    private void machine(String name, String ready) {
        k8s.add("/api/v1/nodes/" + name, "Node", "someone",
                "{\"status\":{\"conditions\":[{\"type\":\"Ready\",\"status\":\"" + ready + "\"}]}}");
    }

    /** A pod that Kubernetes keeps until its machine confirms the end. */
    private void endingPod(String namespace, String name, String machine) {
        k8s.add("/api/v1/namespaces/" + namespace + "/pods/" + name, "Pod", "someone",
                "{\"metadata\":{\"deletionTimestamp\":\"2026-12-29T15:00:00Z\",\"finalizers\":[\"waits-for-its-machine\"]},"
                        + "\"spec\":{\"nodeName\":\"" + machine + "\"}}");
    }

    @Test
    void aMachineThatIsDownDoesNotHoldUpTheRemoval() {
        cleaner.recordBeforeInstall(client);
        installTools();
        machine("master01", "Unknown");
        machine("master02", "True");
        k8s.namespace("my-app");
        endingPod("databases", "redis-operator-1", "master01");
        endingPod("my-app", "not-a8s", "master01");

        assertThat(cleaner.plan(client, cluster).toKeep()).anySatisfy(item -> {
            assertThat(item.name()).isEqualTo("master01");
            assertThat(item.reason()).startsWith("This machine is down");
        });
        ClusterCleanupResult result = clean();

        assertThat(result.leftovers()).isEmpty();
        assertThat(k8s.has("/namespaces/databases")).isFalse();
        assertThat(k8s.has("/pods/not-a8s")).isTrue(); // somebody else's pod is not A8S's to decide about
    }

    @ParameterizedTest
    @ValueSource(strings = {"True", "False"})
    void aMachineThatStillReportsMayFinishItsPodsItself(String ready) {
        cleaner.recordBeforeInstall(client);
        installTools();
        machine("master02", ready);
        endingPod("databases", "redis-operator-1", "master02");

        assertThat(clean().leftovers()).contains("namespace databases");
        assertThat(k8s.has("/pods/redis-operator-1")).isTrue();
    }

    @Test
    void aHiccupWhileReadingDoesNotStopTheRemoval() {
        installTools();
        k8s.failing.put("/persistentvolumes", new int[]{500, 2});
        assertThat(cleaner.plan(client, cluster).canRemove()).isTrue();
    }

    @Test
    void aClusterThatCannotBeReadIsLeftAloneAndTheCauseIsNamed() {
        installTools();
        k8s.failing.put("/persistentvolumes", new int[]{500, 100});
        var adapter = new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());

        ClusterRemovalPlan plan = adapter.planRemoval(cluster);

        assertThat(plan.canRemove()).isFalse();
        assertThat(plan.message()).contains("nothing was deleted").contains("/api/v1/persistentvolumes").contains("etcd is slow");
        assertThat(k8s.writes).isEmpty();
    }

    @Test
    void aTypeThatIsBeingDeletedDoesNotStopTheRemoval() {
        installTools();
        k8s.get("/certificates.cert-manager.io").withObjectProperty("metadata").put("deletionTimestamp", "2026-12-27T16:00:00Z");
        k8s.failing.put("/cert-manager.io/v1/certificates", new int[]{404, 100});
        assertThat(cleaner.plan(client, cluster).canRemove()).isTrue();
    }

    @Test
    void anOfflineAgentNeverMeansThisMachinesOwnCluster() {
        k8s.online = false;
        var adapter = new Fabric8ClusterBootstrapAdapter(new PlatformTelemetryProperties(), k8s, new ArgoCdProperties());

        ClusterRemovalPlan plan = adapter.planRemoval(cluster);
        assertThat(plan.canRemove()).isFalse();
        assertThat(plan.reachable()).isFalse();
        assertThat(adapter.inspectCompatibility(cluster).components())
                .anyMatch(c -> c.message().contains("its agent is offline"));
    }

    private static final class ObjectHolder {
        static void setDefault(FakeKubernetes k8s, String name, String value) {
            k8s.get("/storageclasses/" + name).withObjectProperty("metadata").withObjectProperty("annotations")
                    .put("storageclass.kubernetes.io/is-default-class", value);
        }
    }
}

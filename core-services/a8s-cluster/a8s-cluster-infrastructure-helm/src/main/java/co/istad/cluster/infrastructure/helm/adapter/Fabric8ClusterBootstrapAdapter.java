package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.service.port.output.AgentProxyPort;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.StorageProvider;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ArgoCdAgentStatusInfo;
import co.istad.cluster.service.dto.ArgoCdPortForwardInfo;
import co.istad.cluster.service.dto.ClusterCleanupResult;
import co.istad.cluster.service.dto.ClusterCompatibilityReport;
import co.istad.cluster.service.dto.ClusterCompatibilityReport.ComponentInspectionResult;
import co.istad.cluster.service.dto.ClusterCompatibilityReport.ComponentState;
import co.istad.cluster.service.dto.ClusterPreflightReport;
import co.istad.cluster.service.dto.ClusterRemovalPlan;
import co.istad.cluster.service.dto.LonghornPortForwardInfo;
import co.istad.cluster.service.exception.ClusterRemovalBlockedException;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.DaemonSetBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.*;
import io.fabric8.kubernetes.api.model.networking.v1.IngressClass;
import io.fabric8.kubernetes.api.model.networking.v1.IngressClassBuilder;
import io.fabric8.kubernetes.api.model.rbac.ClusterRole;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBuilder;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBinding;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBindingBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionBuilder;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.api.model.storage.StorageClassBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.LocalPortForward;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import com.sun.net.httpserver.HttpServer;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

@Component
@RequiredArgsConstructor
@Slf4j
public class Fabric8ClusterBootstrapAdapter implements ClusterBootstrapPort {

    private static final long REQUIRED_CPU_MILLIS = 2000;
    private static final long REQUIRED_MEM_MIB = 4096;
    private static final int AGENT_HEALTH_PORT = 8001;
    private static final String AGENT_RESTARTED_AT = "a8s.istad.co/restarted-at";

    private final PlatformTelemetryProperties telemetryProperties;
    private final AgentProxyPort agentProxyPort;
    private final ArgoCdProperties argoCdProperties;
    private final Map<UUID, AutoCloseable> activeLonghornHandles = new ConcurrentHashMap<>();
    private final Map<UUID, LonghornPortForwardInfo> activeLonghornInfos = new ConcurrentHashMap<>();
    private final Set<UUID> cancelledBootstraps = ConcurrentHashMap.newKeySet();
    private final ClusterToolCleaner toolCleaner =
            new ClusterToolCleaner(java.time.Duration.ofMinutes(3), java.time.Duration.ofMillis(2500));

    @org.springframework.beans.factory.annotation.Value("${a8s.registry.url:${HARBOR_REGISTRY_URL:harbor-production.seang.shop}}")
    private String registryUrl;

    @org.springframework.beans.factory.annotation.Value("${a8s.registry.username:${HARBOR_PULL_USERNAME:}}")
    private String registryUsername;

    @org.springframework.beans.factory.annotation.Value("${a8s.registry.password:${HARBOR_PULL_PASSWORD:}}")
    private String registryPassword;

    @org.springframework.beans.factory.annotation.Value("${a8s.registry.secret-name:${HARBOR_PULL_SECRET_NAME:registry-secret}}")
    private String registrySecretName;

    @org.springframework.beans.factory.annotation.Value("${a8s.bridge.argocd-host:}")
    private String bridgeArgoCdHost;

    @org.springframework.beans.factory.annotation.Value("${a8s.bridge.harbor-host:}")
    private String bridgeHarborHost;

    @org.springframework.beans.factory.annotation.Value("${a8s.bridge.image:cloudflare/cloudflared:2026.12.2}")
    private String bridgeImage;

    @org.springframework.beans.factory.annotation.Value("${a8s.bridge.helper-image:busybox:1.37}")
    private String bridgeHelperImage;

    @org.springframework.beans.factory.annotation.Value("${argocd.gitops-repo-token:${GITOPS_GITHUB_TOKEN:}}")
    private String gitopsRepoTokenFallback;

    @org.springframework.beans.factory.annotation.Value("${a8s.tls.cluster-issuer-name:${A8S_TLS_CLUSTER_ISSUER:letsencrypt-prod}}")
    private String tlsClusterIssuerName;

    @org.springframework.beans.factory.annotation.Value("${a8s.tls.acme-email:${A8S_TLS_ACME_EMAIL:pengseangsim210@gmail.com}}")
    private String tlsAcmeEmail;

    @org.springframework.beans.factory.annotation.Value("${a8s.tls.acme-server:${A8S_TLS_ACME_SERVER:https://acme-v02.api.letsencrypt.org/directory}}")
    private String tlsAcmeServer;

    @org.springframework.beans.factory.annotation.Value("${a8s.tls.ingress-class-name:${A8S_INGRESS_CLASS_NAME:traefik}}")
    private String tlsIngressClassName;

    private String resolveGitopsRepoToken() {
        String token = argoCdProperties.getGitopsRepoToken();
        if (token != null && !token.isBlank()) return token.trim();
        return gitopsRepoTokenFallback != null ? gitopsRepoTokenFallback.trim() : "";
    }

    /**
     * On service startup, automatically ensures the centralized Argo CD Hub cluster has
     * the GitOps repository credentials Secret (using GITOPS_GITHUB_TOKEN from secrets.properties),
     * eliminating manual kubectl secret creation on the Hub.
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void ensureHubGitOpsRepoCredsOnStartup() {
        if (!argoCdProperties.isEnabled()) return;
        Thread t = new Thread(() -> {
            try (KubernetesClient hubClient = buildHubKubernetesClient()) {
                ensureHubGitOpsRepoCreds(hubClient);
                ensureHubControllerScopedForAgent(hubClient);
            } catch (Exception ex) {
                log.warn("Could not auto-configure Central Argo CD Hub on startup: {}", ex.getMessage());
            }
        }, "argocd-hub-repo-creds-init");
        t.setDaemon(true);
        t.start();
    }

    /**
     * In Argo CD Agent managed mode, the Hub's argocd-application-controller must NOT reconcile
     * cluster-* namespaces (spoke agents do that and stream live status back to Hub).
     * Ensuring ARGOCD_APPLICATION_NAMESPACES="" on the Hub controller prevents Hub from overwriting
     * spoke status with "error getting openapi resources" even on a fresh Hub VM.
     */
    private void ensureHubControllerScopedForAgent(KubernetesClient hubClient) {
        try {
            StatefulSet sts = hubClient.apps().statefulSets()
                    .inNamespace("argocd")
                    .withName("argocd-application-controller")
                    .get();
            if (sts == null || sts.getSpec() == null || sts.getSpec().getTemplate() == null
                    || sts.getSpec().getTemplate().getSpec() == null
                    || sts.getSpec().getTemplate().getSpec().getContainers() == null
                    || sts.getSpec().getTemplate().getSpec().getContainers().isEmpty()) {
                return;
            }
            Container container = sts.getSpec().getTemplate().getSpec().getContainers().get(0);
            List<EnvVar> env = container.getEnv();
            boolean alreadyScoped = env != null && env.stream().anyMatch(e ->
                    "ARGOCD_APPLICATION_NAMESPACES".equals(e.getName()) && "argocd".equals(e.getValue()));
            if (alreadyScoped) {
                return;
            }
            hubClient.apps().statefulSets()
                    .inNamespace("argocd")
                    .withName("argocd-application-controller")
                    .edit(s -> {
                        Container c = s.getSpec().getTemplate().getSpec().getContainers().get(0);
                        List<EnvVar> updated = c.getEnv() != null ? new ArrayList<>(c.getEnv()) : new ArrayList<>();
                        updated.removeIf(e -> "ARGOCD_APPLICATION_NAMESPACES".equals(e.getName()));
                        updated.add(new EnvVarBuilder().withName("ARGOCD_APPLICATION_NAMESPACES").withValue("argocd").build());
                        c.setEnv(updated);
                        return s;
                    });
            log.info("Configured Central Argo CD Hub 'argocd-application-controller' with ARGOCD_APPLICATION_NAMESPACES=\"argocd\" for Agent managed mode.");
        } catch (Exception ex) {
            log.debug("Could not scope Hub argocd-application-controller for Agent mode: {}", ex.getMessage());
        }
    }

    private void ensureHubGitOpsRepoCreds(KubernetesClient hubClient) {
        String token = resolveGitopsRepoToken();
        if (token.isBlank()) return;

        String secretName = (argoCdProperties.getGitopsRepoSecretName() != null && !argoCdProperties.getGitopsRepoSecretName().isBlank())
                ? argoCdProperties.getGitopsRepoSecretName().trim() : "github-seang454-repo-creds";
        String repoUrl = (argoCdProperties.getGitopsRepoUrl() != null && !argoCdProperties.getGitopsRepoUrl().isBlank())
                ? argoCdProperties.getGitopsRepoUrl().trim() : "https://github.com/seang454";
        String repoUser = (argoCdProperties.getGitopsRepoUsername() != null && !argoCdProperties.getGitopsRepoUsername().isBlank())
                ? argoCdProperties.getGitopsRepoUsername().trim() : "seang454";

        ensureNamespace(hubClient, "argocd");
        Secret repoCreds = new SecretBuilder()
                .withNewMetadata()
                .withName(secretName)
                .withNamespace("argocd")
                .addToLabels("argocd.argoproj.io/secret-type", "repo-creds")
                .addToLabels("app.kubernetes.io/managed-by", "a8s-cluster")
                .endMetadata()
                .withType("Opaque")
                .addToStringData("type", "git")
                .addToStringData("url", repoUrl)
                .addToStringData("username", repoUser)
                .addToStringData("password", token.trim())
                .build();
        hubClient.secrets().inNamespace("argocd").resource(repoCreds).forceConflicts().serverSideApply();
        log.info("Ensured Central Argo CD Hub repo-creds Secret 'argocd/{}' for '{}'.", secretName, repoUrl);
    }

    @Override
    public void cancelBootstrap(UUID clusterId) {
        if (clusterId != null) {
            cancelledBootstraps.add(clusterId);
        }
    }

    @Override
    public boolean isBootstrapCancelled(UUID clusterId) {
        return clusterId != null && (cancelledBootstraps.contains(clusterId) || Thread.currentThread().isInterrupted());
    }
    private final Map<UUID, AutoCloseable> activeArgoCdHandles = new ConcurrentHashMap<>();
    private final Map<UUID, ArgoCdPortForwardInfo> activeArgoCdInfos = new ConcurrentHashMap<>();

    @Override
    public ClusterPreflightReport runPreflightSizing(ClusterAggregate cluster) {
        log.info("Running preflight sizing analysis on cluster '{}'", cluster.getName());
        try (KubernetesClient client = getClient(cluster)) {
            List<Node> nodes = client.nodes().list().getItems();
            List<Pod> pods = client.pods().inAnyNamespace().list().getItems();

            long totalAllocCpuMillis = 0;
            long totalAllocMemMiB = 0;
            long totalReqCpuMillis = 0;
            long totalReqMemMiB = 0;
            int schedulableNodes = 0;
            Set<String> reservedNodes = new HashSet<>();

            for (Node node : nodes) {
                boolean isTainted = node.getSpec() != null && node.getSpec().getTaints() != null &&
                        node.getSpec().getTaints().stream().anyMatch(t ->
                                "node-role.kubernetes.io/control-plane".equals(t.getKey()) ||
                                "node-role.kubernetes.io/master".equals(t.getKey()));

                if (isTainted) {
                    reservedNodes.add(node.getMetadata().getName());
                    continue;
                }

                schedulableNodes++;
                Map<String, Quantity> allocatable = node.getStatus().getAllocatable();
                if (allocatable != null) {
                    Quantity cpu = allocatable.get("cpu");
                    Quantity mem = allocatable.get("memory");
                    totalAllocCpuMillis += parseCpuToMillis(cpu);
                    totalAllocMemMiB += parseMemToMiB(mem);
                }
            }

            for (Pod pod : pods) {
                String phase = pod.getStatus() != null ? pod.getStatus().getPhase() : null;
                if ("Succeeded".equalsIgnoreCase(phase) || "Failed".equalsIgnoreCase(phase)) {
                    continue;
                }
                // What runs on the control-plane nodes takes nothing from the nodes counted above
                if (pod.getSpec() != null && pod.getSpec().getNodeName() != null
                        && reservedNodes.contains(pod.getSpec().getNodeName())) {
                    continue;
                }

                if (pod.getSpec() != null && pod.getSpec().getContainers() != null) {
                    for (Container container : pod.getSpec().getContainers()) {
                        ResourceRequirements reqs = container.getResources();
                        if (reqs != null && reqs.getRequests() != null) {
                            Quantity reqCpu = reqs.getRequests().get("cpu");
                            Quantity reqMem = reqs.getRequests().get("memory");
                            totalReqCpuMillis += parseCpuToMillis(reqCpu);
                            totalReqMemMiB += parseMemToMiB(reqMem);
                        }
                    }
                }
            }

            long availCpu = Math.max(0, totalAllocCpuMillis - totalReqCpuMillis);
            long availMem = Math.max(0, totalAllocMemMiB - totalReqMemMiB);
            boolean canFit = availCpu >= REQUIRED_CPU_MILLIS && availMem >= REQUIRED_MEM_MIB;

            String summary = String.format(Locale.ROOT,
                    "Schedulable Nodes: %d | Available CPU: %.1f cores | Available RAM: %.1f GiB | Fit: %s",
                    schedulableNodes, availCpu / 1000.0, availMem / 1024.0,
                    canFit ? "YES" : String.format(Locale.ROOT, "NO (A8S needs %.1f cores and %.1f GiB free)",
                            REQUIRED_CPU_MILLIS / 1000.0, REQUIRED_MEM_MIB / 1024.0));

            return new ClusterPreflightReport(
                    schedulableNodes, totalAllocCpuMillis, totalAllocMemMiB,
                    totalReqCpuMillis, totalReqMemMiB, availCpu, availMem, canFit, summary
            );
        } catch (Exception ex) {
            log.error("Failed to run preflight sizing on cluster '{}': {}", cluster.getName(), ex.getMessage());
            return new ClusterPreflightReport(0, 0, 0, 0, 0, 0, 0, false, "Preflight failed: " + ex.getMessage());
        }
    }

    @Override
    public ClusterCompatibilityReport inspectCompatibility(ClusterAggregate cluster) {
        log.info("Running safe read-only compatibility scan on cluster '{}'", cluster.getName());
        List<ComponentInspectionResult> results = new ArrayList<>();

        try (KubernetesClient client = getClient(cluster)) {
            // 1. StorageClass check
            inspectStorage(client, results);

            // 2. IngressClass check
            inspectIngress(client, results);

            // 3. Cert-Manager check
            inspectCertManager(client, results);

            // 4. Database Operators (CNPG, Mongo, Redis, PXC, K8ssandra)
            inspectOperator(client, "PostgresOperator", "clusters.postgresql.cnpg.io", "cnpg-system", "cnpg-controller-manager", "postgresql.cnpg.io/v1", results);
            inspectOperator(client, "MongoOperator", "perconaservermongodbs.psmdb.percona.com", "databases", "percona-server-mongodb-operator", "psmdb.percona.com/v1", results);
            inspectOperator(client, "RedisOperator", "redises.redis.redis.opstreelabs.in", "databases", "redis-operator", "redis.redis.opstreelabs.in/v1beta2", results);
            inspectOperator(client, "MySQLOperator", "perconaxtradbclusters.pxc.percona.com", "databases", "percona-xtradb-cluster-operator", "pxc.percona.com/v1", results);
            inspectOperator(client, "CassandraOperator", "k8ssandraclusters.k8ssandra.io", "databases", "k8ssandra-operator", "k8ssandra.io/v1alpha1", results);

            // 5. Argo CD (Stage 1 - skip if already installed)
            inspectArgoCd(client, results);

            // 6. Kubernetes Metrics Server (live CPU/Memory & HPA)
            inspectMetricsServer(client, results);

            // 7. The owner's own tools, under any name: these lines replace the guesses above
            Map<String, String> owned = findOwnerTools(client);
            owned.forEach((tool, where) -> {
                if (tool.equals(OwnerTools.WEB_PORTS) && owned.containsKey(OwnerTools.TRAEFIK)) return;
                String name = OwnerTools.componentOf(tool);
                results.removeIf(result -> name.equals(result.componentName()));
                results.add(new ComponentInspectionResult(name, ComponentState.COMPATIBLE, where, where, OwnerTools.describe(tool, where)));
            });

            boolean hasConflict = results.stream().anyMatch(r -> r.state() == ComponentState.CONFLICT);
            boolean canProceed = !hasConflict;
            String status = canProceed ? "COMPATIBLE" : "CONFLICT_PAUSED";
            String recommendation = canProceed ?
                    "All components are compatible or safe to install." :
                    "Conflicts detected. Platform will NOT touch remote cluster. Resolve conflicts or remove cluster.";

            return new ClusterCompatibilityReport(canProceed, status, results, recommendation);
        } catch (Exception ex) {
            log.error("Error inspecting cluster compatibility: {}", ex.getMessage(), ex);
            boolean noAnswer = ex instanceof io.fabric8.kubernetes.client.KubernetesClientException || ex instanceof IllegalStateException;
            results.add(new ComponentInspectionResult(noAnswer ? "API Connectivity" : "Cluster check", ComponentState.CONFLICT, "Unknown", "Valid K8s API",
                    (noAnswer ? "The cluster did not answer: " : "A8S failed while checking, which is a fault in A8S and not in the cluster: ") + ex.getMessage()));
            return new ClusterCompatibilityReport(false, "CONFLICT_PAUSED", results,
                    "The cluster could not be checked, so nothing was installed.");
        }
    }

    @Override
    public boolean executeIdempotentBootstrap(ClusterAggregate cluster, ClusterCompatibilityReport report) {
        log.info("Executing full idempotent bootstrap pipeline for cluster '{}'", cluster.getName());
        if (cluster.getId() != null) {
            cancelledBootstraps.remove(cluster.getId());
        }
        try (KubernetesClient client = getClient(cluster)) {
            if (isBootstrapCancelled(cluster.getId())) return false;
            // Before anything is installed: note what the user already had, so removal leaves it alone
            try {
                toolCleaner.recordBeforeInstall(client);
            } catch (Exception ex) {
                log.warn("Could not record the tools already on cluster '{}': {}", cluster.getName(), ex.getMessage());
            }

            // Read this again right before installing. If it fails, stop: installing blindly could break the owner's tools.
            Map<String, String> owned = findOwnerTools(client);
            owned.forEach((tool, where) -> log.info("Cluster '{}': {} - {}", cluster.getName(), tool, OwnerTools.describe(tool, where)));

            // Step 3: Ensure core platform namespaces exist
            ensureNamespace(client, "databases");
            ensureNamespace(client, "cnpg-system");
            ensureNamespace(client, "a8s-system");
            ensureNamespace(client, "monitoring");

            if (isBootstrapCancelled(cluster.getId())) return false;
            // Step 3a: Provision Storage based on user selection
            provisionStorage(client, cluster, owned);

            if (isBootstrapCancelled(cluster.getId())) return false;
            // Step 3b (cont): Inject Dynamic Cluster Identity & Telemetry Credentials
            injectClusterIdentity(client, cluster);

            if (isBootstrapCancelled(cluster.getId())) return false;
            // Steps 4 & 5: Ensure Missing Prerequisites & Database Operators
            deployMissingComponents(client, report, cluster, owned);

            if (isBootstrapCancelled(cluster.getId())) return false;
            // Step 5b: Stage 1 - Idempotently install Argo CD (same as Kubespray argocd_enabled: true; skip if already present)
            if (argoCdProperties.isBootstrapEnabled() && !owned.containsKey(OwnerTools.ARGOCD)) {
                deployArgoCdIfMissing(client, cluster);
            }

            if (isBootstrapCancelled(cluster.getId())) return false;
            // Step 6: Deploy Edge Observability Agents (Alloy & Thanos Sidecar configs)
            deployTelemetryShippers(client, cluster);

            log.info("Cluster '{}' idempotent bootstrap completed successfully.", cluster.getName());
            return true;
        } catch (Exception ex) {
            log.error("Error executing idempotent bootstrap on cluster '{}': {}", cluster.getName(), ex.getMessage(), ex);
            return false;
        }
    }

    @Override
    public ClusterRemovalPlan planRemoval(ClusterAggregate cluster) {
        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        if (!hasKubeconfig && !agentProxyPort.isAgentConnected(cluster.getId())) {
            return ClusterRemovalPlan.unreachable("The A8S agent on this cluster is offline, so A8S cannot remove its tools.");
        }
        try (KubernetesClient client = getClient(cluster)) {
            return toolCleaner.plan(client, cluster);
        } catch (Exception ex) {
            log.warn("Could not check cluster '{}' before removal: {}", cluster.getName(), ex.getMessage());
            String reason = String.valueOf(ex.getMessage()).replace("https://kubernetes.default.svc", "").trim();
            return ClusterRemovalPlan.unreachable("A8S could not read this cluster, so nothing was deleted. Reason: "
                    + (reason.length() > 300 ? reason.substring(0, 300) + "..." : reason));
        }
    }

    @Override
    public ClusterCleanupResult removeInstalledTools(
            ClusterAggregate cluster,
            Set<String> confirmedTools,
            java.util.function.Consumer<String> logConsumer
    ) {
        stopLonghornPortForward(cluster.getId());
        stopArgoCdPortForward(cluster.getId());
        try (KubernetesClient client = getClient(cluster)) {
            return toolCleaner.clean(client, cluster, confirmedTools,
                    (release, namespace, timeout) -> uninstallHelmRelease(cluster, release, namespace, timeout),
                    () -> {
                        boolean usedHub = cluster.getArgocdAgentStatus() != null
                                && !"NOT_CONNECTED".equalsIgnoreCase(cluster.getArgocdAgentStatus());
                        return disconnectFromHub(cluster) || !usedHub ? null : "its entry in the central Argo CD";
                    },
                    logConsumer);
        } catch (ClusterRemovalBlockedException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Removing the tools on cluster '{}' failed: {}", cluster.getName(), ex.getMessage());
            return new ClusterCleanupResult(List.of(String.valueOf(ex.getMessage())), List.of());
        } finally {
            cancelledBootstraps.remove(cluster.getId());
        }
    }

    @Override
    public boolean disconnectFromHub(ClusterAggregate cluster) {
        return deleteHubNamespace(cluster);
    }

    private void uninstallHelmRelease(ClusterAggregate cluster, String release, String namespace, String timeout) throws Exception {
        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        if (!hasKubeconfig) {
            AgentProxyPort.HelmCommandResult result = agentProxyPort.executeHelmCommand(
                    cluster.getId(), "UNINSTALL", release, namespace, null, null, null, null, timeout);
            if (!result.success()) throw new IllegalStateException(result.output());
            return;
        }
        try (HelmKubeconfigContext helmCtx = prepareHelmKubeconfig(cluster, "a8s-kubeconfig-teardown-")) {
            runHelmCommand(List.of("helm", "uninstall", release, "--namespace", namespace, "--wait", "--timeout", timeout),
                    helmCtx.kubeconfigArgs(), null);
        }
    }

    /**
     * Injects a8s-cluster-identity ConfigMap and a8s-telemetry-credentials Secret
     * into the cluster's 'a8s-system' namespace so edge agents dynamically know their identity.
     */
    private void injectClusterIdentity(KubernetesClient client, ClusterAggregate cluster) {
        log.info("Injecting dynamic cluster identity into 'a8s-system' for cluster '{}' ({})", cluster.getName(), cluster.getId());

        Map<String, String> identityData = new LinkedHashMap<>();
        identityData.put("CLUSTER_ID", cluster.getId().toString());
        identityData.put("CLUSTER_NAME", cluster.getName());
        identityData.put("WORKSPACE_ID", cluster.getWorkspaceId() != null ? cluster.getWorkspaceId().toString() : "");
        identityData.put("ENVIRONMENT", cluster.getEnvironment() != null ? cluster.getEnvironment().name() : "PRODUCTION");
        identityData.put("PROVIDER", cluster.getProvider() != null ? cluster.getProvider().name() : "CUSTOM");
        identityData.put("CENTRAL_KAFKA_ENDPOINT", telemetryProperties.getCentralKafkaEndpoint());
        identityData.put("CENTRAL_S3_ENDPOINT", telemetryProperties.getCentralS3Endpoint());
        identityData.put("CENTRAL_LOKI_ENDPOINT", telemetryProperties.getCentralLokiEndpoint());
        identityData.put("CENTRAL_OTLP_ENDPOINT", telemetryProperties.getCentralOtlpEndpoint());
        identityData.put("CENTRAL_THANOS_ENDPOINT", telemetryProperties.getCentralThanosEndpoint());

        ConfigMap identityCm = new ConfigMapBuilder()
                .withNewMetadata()
                .withName("a8s-cluster-identity")
                .withNamespace("a8s-system")
                .addToLabels("app.kubernetes.io/part-of", "a8s-platform")
                .endMetadata()
                .withData(identityData)
                .build();
        client.configMaps().inNamespace("a8s-system").resource(identityCm).serverSideApply();

        Map<String, String> credsData = new LinkedHashMap<>();
        credsData.put("S3_BUCKET", telemetryProperties.getCentralS3Bucket());
        credsData.put("S3_PREFIX", cluster.getId().toString());
        credsData.put("S3_ACCESS_KEY", telemetryProperties.getS3AccessKey());
        credsData.put("S3_SECRET_KEY", telemetryProperties.getS3SecretKey());
        credsData.put("KAFKA_SASL_MECHANISM", telemetryProperties.getKafkaSaslMechanism());
        if (telemetryProperties.getCfAccessClientId() != null && !telemetryProperties.getCfAccessClientId().isBlank()) {
            credsData.put("CF_ACCESS_CLIENT_ID", telemetryProperties.getCfAccessClientId().trim());
        }
        if (telemetryProperties.getCfAccessClientSecret() != null && !telemetryProperties.getCfAccessClientSecret().isBlank()) {
            credsData.put("CF_ACCESS_CLIENT_SECRET", telemetryProperties.getCfAccessClientSecret().trim());
        }

        Secret credsSecret = new SecretBuilder()
                .withNewMetadata()
                .withName("a8s-telemetry-credentials")
                .withNamespace("a8s-system")
                .addToLabels("app.kubernetes.io/part-of", "a8s-platform")
                .endMetadata()
                .withStringData(credsData)
                .build();
        client.secrets().inNamespace("a8s-system").resource(credsSecret).serverSideApply();

        log.info("Successfully injected 'a8s-cluster-identity' and 'a8s-telemetry-credentials' into cluster '{}'", cluster.getName());
    }

    /**
     * Deploys missing operators and prerequisites safely based on the inspection report.
     */
    /** The owner's own tools, wherever they run. */
    private Map<String, String> findOwnerTools(KubernetesClient client) {
        Map<String, String> owned = OwnerTools.find(client);
        // Helm installs Longhorn the same way for everyone, so only A8S's own record can tell them apart.
        if (owned.containsKey(OwnerTools.LONGHORN) && toolCleaner.isRecordedAsOurs(client, "longhorn")) {
            owned.remove(OwnerTools.LONGHORN);
        }
        return owned;
    }

    /**
     * Deploys A8S's Traefik, unless the owner already serves web traffic: two of them cannot share ports 80 and
     * 443. One that A8S added before and that never got those ports is removed again.
     */
    private void deployTraefikUnlessOwned(KubernetesClient client, Map<String, String> owned) {
        if (!OwnerTools.handlesWebTraffic(owned)) {
            ensureTraefikIngressController(client);
            return;
        }
        var ours = client.apps().daemonSets().inNamespace("a8s-system").withName("traefik-ingress");
        DaemonSet stuck = ours.get();
        if (stuck != null) {
            Integer ready = stuck.getStatus() != null ? stuck.getStatus().getNumberReady() : null;
            if (ready != null && ready > 0) {
                ensureTraefikIngressController(client); // it works, so both get along here
                return;
            }
            ours.delete();
            client.services().inNamespace("a8s-system").withName("traefik-ingress").delete();
            log.info("Removed A8S's own Traefik, which never started because the owner's uses ports 80 and 443.");
        }
        if (client.network().v1().ingressClasses().withName("traefik").get() == null) {
            log.warn("There is no ingress class 'traefik', so sites deployed by A8S will not be reachable until the owner adds one.");
        }
    }

    private void deployMissingComponents(KubernetesClient client, ClusterCompatibilityReport report,
                                         ClusterAggregate cluster, Map<String, String> owned) {
        if (report != null && report.components() != null) {
            for (ComponentInspectionResult component : report.components()) {
                boolean fromOwner = owned.keySet().stream()
                        .anyMatch(tool -> component.componentName().equals(OwnerTools.componentOf(tool)));
                if (component.state() == ComponentState.MISSING && !fromOwner) {
                    log.info("Provisioning missing component '{}' into cluster...", component.componentName());
                    switch (component.componentName()) {
                        case "StorageClass" -> {
                            // Storage is handled by provisionStorage() — skip here
                            log.info("StorageClass provisioning handled by provisionStorage(), skipping in component loop.");
                        }
                        case "IngressController" -> deployTraefikUnlessOwned(client, owned);
                        case "CertManager" -> ensureCertManager(client);
                        case "MetricsServer" -> ensureMetricsServer(client);
                        case "PostgresOperator" -> deployCloudNativePG(client);
                        case "RedisOperator" -> deployRedisOperator(client);
                        case "MongoOperator" -> deployMongoPsmdbOperator(client);
                        case "MySQLOperator" -> deployMysqlPxcOperator(client);
                        case "CassandraOperator" -> deployK8ssandraOperator(client, owned);
                        case "ArgoCD" -> {
                            if (argoCdProperties.isBootstrapEnabled()) {
                                deployArgoCdIfMissing(client, cluster);
                            }
                        }
                        default -> log.info("Handled component: {}", component.componentName());
                    }
                }
            }
        }

        // Failsafe: ensure database operators and ingress controller exist, except where the owner has their own
        ensureOperatorDeploymentsIfMissing(client, owned);
    }

    private void ensureAllDatabaseCrds(KubernetesClient client) {
        log.info("Pre-registering all database CRDs before launching operator pods...");
        // 1. PostgreSQL (CloudNativePG)
        repairPostgresScope(client);
        ensureCrd(client, "clusters.postgresql.cnpg.io", "postgresql.cnpg.io", "Cluster", "clusters", "cluster", "v1");
        ensureCrd(client, "backups.postgresql.cnpg.io", "postgresql.cnpg.io", "Backup", "backups", "backup", "v1");
        ensureCrd(client, "poolers.postgresql.cnpg.io", "postgresql.cnpg.io", "Pooler", "poolers", "pooler", "v1");
        ensureCrd(client, "scheduledbackups.postgresql.cnpg.io", "postgresql.cnpg.io", "ScheduledBackup", "scheduledbackups", "scheduledbackup", "v1");

        // 2. Redis Operator
        ensureCrd(client, "redises.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "Redis", "redises", "redis", "v1beta2");
        ensureCrd(client, "redisclusters.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "RedisCluster", "redisclusters", "rediscluster", "v1beta2");
        ensureCrd(client, "redisreplications.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "RedisReplication", "redisreplications", "redisreplication", "v1beta2");
        ensureCrd(client, "redissentinels.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "RedisSentinel", "redissentinels", "redissentinel", "v1beta2");

        // 3. Percona Server MongoDB
        ensureCrd(client, "perconaservermongodbs.psmdb.percona.com", "psmdb.percona.com", "PerconaServerMongoDB", "perconaservermongodbs", "perconaservermongodb", "v1", "v1-15-0");
        ensureCrd(client, "perconaservermongodbbackups.psmdb.percona.com", "psmdb.percona.com", "PerconaServerMongoDBBackup", "perconaservermongodbbackups", "perconaservermongodbbackup", "v1", "v1-15-0");
        ensureCrd(client, "perconaservermongodbrestores.psmdb.percona.com", "psmdb.percona.com", "PerconaServerMongoDBRestore", "perconaservermongodbrestores", "perconaservermongodbrestore", "v1", "v1-15-0");
        ensureCrd(client, "perconaservermongodbclustersyncs.psmdb.percona.com", "psmdb.percona.com", "PerconaServerMongoDBClusterSync", "perconaservermongodbclustersyncs", "perconaservermongodbclustersync", "v1", "v1-15-0");

        // 4. Percona XtraDB Cluster (MySQL)
        ensureCrd(client, "perconaxtradbclusters.pxc.percona.com", "pxc.percona.com", "PerconaXtraDBCluster", "perconaxtradbclusters", "perconaxtradbcluster", "v1", "v1-14-0");
        ensureCrd(client, "perconaxtradbclusterbackups.pxc.percona.com", "pxc.percona.com", "PerconaXtraDBClusterBackup", "perconaxtradbclusterbackups", "perconaxtradbclusterbackup", "v1", "v1-14-0");
        ensureCrd(client, "perconaxtradbclusterrestores.pxc.percona.com", "pxc.percona.com", "PerconaXtraDBClusterRestore", "perconaxtradbclusterrestores", "perconaxtradbclusterrestore", "v1", "v1-14-0");

        // 5. K8ssandra & cass-operator
        ensureCrd(client, "k8ssandraclusters.k8ssandra.io", "k8ssandra.io", "K8ssandraCluster", "k8ssandraclusters", "k8ssandracluster", "v1alpha1");
        ensureCrd(client, "clientconfigs.config.k8ssandra.io", "config.k8ssandra.io", "ClientConfig", "clientconfigs", "clientconfig", "v1beta1");
        ensureCrd(client, "replicatedsecrets.replication.k8ssandra.io", "replication.k8ssandra.io", "ReplicatedSecret", "replicatedsecrets", "replicatedsecret", "v1alpha1");
        ensureCrd(client, "cassandradatacenters.cassandra.datastax.com", "cassandra.datastax.com", "CassandraDatacenter", "cassandradatacenters", "cassandradatacenter", "v1beta1");
        ensureCrd(client, "cassandrabackups.medusa.k8ssandra.io", "medusa.k8ssandra.io", "CassandraBackup", "cassandrabackups", "cassandrabackup", "v1alpha1");
        ensureCrd(client, "cassandrarestores.medusa.k8ssandra.io", "medusa.k8ssandra.io", "CassandraRestore", "cassandrarestores", "cassandrarestore", "v1alpha1");
        ensureCrd(client, "medusabackups.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaBackup", "medusabackups", "medusabackup", "v1alpha1");
        ensureCrd(client, "medusabackupjobs.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaBackupJob", "medusabackupjobs", "medusabackupjob", "v1alpha1");
        ensureCrd(client, "medusabackupschedules.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaBackupSchedule", "medusabackupschedules", "medusabackupschedule", "v1alpha1");
        ensureCrd(client, "medusaconfigurations.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaConfiguration", "medusaconfigurations", "medusaconfiguration", "v1alpha1");
        ensureCrd(client, "medusarestores.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaRestore", "medusarestores", "medusarestore", "v1alpha1");
        ensureCrd(client, "medusarestorejobs.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaRestoreJob", "medusarestorejobs", "medusarestorejob", "v1alpha1");
        ensureCrd(client, "medusatasks.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaTask", "medusatasks", "medusatask", "v1alpha1");
        ensureCrd(client, "reapers.reaper.k8ssandra.io", "reaper.k8ssandra.io", "Reaper", "reapers", "reaper", "v1alpha1");
        ensureCrd(client, "stargates.stargate.k8ssandra.io", "stargate.k8ssandra.io", "Stargate", "stargates", "stargate", "v1alpha1");
        ensureCrd(client, "cassandratasks.control.k8ssandra.io", "control.k8ssandra.io", "CassandraTask", "cassandratasks", "cassandratask", "v1alpha1");
        ensureCrd(client, "k8ssandratasks.control.k8ssandra.io", "control.k8ssandra.io", "K8ssandraTask", "k8ssandratasks", "k8ssandratask", "v1alpha1");

        log.info("All database CRDs registered. Allowing kube-apiserver discovery aggregator to synchronize...");
        try {
            Thread.sleep(5000);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void ensureOperatorDeploymentsIfMissing(KubernetesClient client, Map<String, String> owned) {
        // 0. Register all database CRDs first before starting operator pods to avoid startup race conditions
        ensureAllDatabaseCrds(client);

        try {
            deployTraefikUnlessOwned(client, owned);
        } catch (Exception ex) {
            log.warn("Check/deploy Traefik Ingress: {}", ex.getMessage());
        }

        try {
            if (!owned.containsKey(OwnerTools.POSTGRES)) deployCloudNativePG(client);
        } catch (Exception ex) {
            log.warn("Check/deploy PostgresOperator: {}", ex.getMessage());
        }

        try {
            if (!owned.containsKey(OwnerTools.REDIS)) deployRedisOperator(client);
        } catch (Exception ex) {
            log.warn("Check/deploy RedisOperator: {}", ex.getMessage());
        }

        try {
            if (!owned.containsKey(OwnerTools.MONGODB)) deployMongoPsmdbOperator(client);
        } catch (Exception ex) {
            log.warn("Check/deploy MongoOperator: {}", ex.getMessage());
        }

        try {
            if (!owned.containsKey(OwnerTools.MYSQL)) deployMysqlPxcOperator(client);
        } catch (Exception ex) {
            log.warn("Check/deploy MySQLOperator: {}", ex.getMessage());
        }

        try {
            if (!owned.containsKey(OwnerTools.CERT_MANAGER)) ensureCertManager(client);
        } catch (Exception ex) {
            log.warn("Check/deploy CertManager: {}", ex.getMessage());
        }

        try {
            if (!owned.containsKey(OwnerTools.CASSANDRA)) deployK8ssandraOperator(client, owned);
        } catch (Exception ex) {
            log.warn("Check/deploy CassandraOperator: {}", ex.getMessage());
        }
    }

    /**
     * Deploys Traefik Ingress Controller into a8s-system with hostPort binding.
     */
    private void ensureTraefikIngressController(KubernetesClient client) {
        log.info("Provisioning Traefik Ingress Controller into 'a8s-system'...");
        try {
            // 0. Ensure Traefik v3 CRDs (IngressRoute, IngressRouteTCP, TLSOption, etc.) are installed
            final String TRAEFIK_CRD_URL = "https://raw.githubusercontent.com/traefik/traefik/v3.1.0/docs/content/reference/dynamic-configuration/kubernetes-crd-definition-v1.yml";
            try (InputStream crdStream = URI.create(TRAEFIK_CRD_URL).toURL().openStream()) {
                client.load(crdStream).serverSideApply();
                log.info("Ensured Traefik v3 CRDs (IngressRouteTCP, TLSOption, etc.) are installed.");
            } catch (Exception crdEx) {
                log.warn("Could not apply Traefik CRDs from upstream (non-fatal if already installed): {}", crdEx.getMessage());
            }

            // 1. IngressClass
            IngressClass ingressClass = new IngressClassBuilder()
                    .withNewMetadata()
                    .withName("traefik")
                    .addToAnnotations("ingressclass.kubernetes.io/is-default-class", "true")
                    .endMetadata()
                    .withNewSpec()
                    .withController("traefik.io/ingress-controller")
                    .endSpec()
                    .build();
            client.network().v1().ingressClasses().resource(ingressClass).serverSideApply();

            // 2. ServiceAccount
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata()
                    .withName("traefik-ingress-controller")
                    .withNamespace("a8s-system")
                    .endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("a8s-system").resource(sa).serverSideApply();

            // 3. ClusterRole (supports HTTP Ingress + Traefik CRDs including IngressRouteTCP for DB routing)
            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata()
                    .withName("traefik-ingress-controller")
                    .endMetadata()
                    .addNewRule()
                    .addToApiGroups("", "extensions", "networking.k8s.io", "discovery.k8s.io", "traefik.io", "traefik.containo.us")
                    .addToResources(
                            "services", "endpoints", "endpointslices", "secrets", "nodes",
                            "ingresses", "ingressclasses",
                            "ingressroutes", "ingressroutetcps", "ingressrouteudps",
                            "middlewares", "middlewaretcps",
                            "tlsoptions", "tlsstores",
                            "traefikservices", "serverstransports", "serverstransporttcps"
                    )
                    .addToVerbs("get", "list", "watch")
                    .endRule()
                    .addNewRule()
                    .addToApiGroups("", "networking.k8s.io")
                    .addToResources("services/status", "ingresses/status")
                    .addToVerbs("update", "patch")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            // 4. ClusterRoleBinding
            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata()
                    .withName("traefik-ingress-controller")
                    .endMetadata()
                    .withNewRoleRef()
                    .withApiGroup("rbac.authorization.k8s.io")
                    .withKind("ClusterRole")
                    .withName("traefik-ingress-controller")
                    .endRoleRef()
                    .addNewSubject()
                    .withKind("ServiceAccount")
                    .withName("traefik-ingress-controller")
                    .withNamespace("a8s-system")
                    .endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            // 5. DaemonSet with hostPort binding for HTTP/HTTPS + all 7 Database TCP entrypoints
            try {
                client.apps().deployments().inNamespace("a8s-system").withName("traefik-ingress").delete();
            } catch (Exception ignored) {
                // Ignore if legacy Deployment does not exist
            }

            Map<String, String> labels = Map.of("app.kubernetes.io/name", "traefik-ingress", "app.kubernetes.io/part-of", "a8s-platform");
            DaemonSet traefikDs = new DaemonSetBuilder()
                    .withNewMetadata()
                    .withName("traefik-ingress")
                    .withNamespace("a8s-system")
                    .withLabels(labels)
                    .endMetadata()
                    .withNewSpec()
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("traefik-ingress-controller")
                    .addNewToleration()
                    .withKey("node-role.kubernetes.io/control-plane")
                    .withOperator("Exists")
                    .withEffect("NoSchedule")
                    .endToleration()
                    .addNewToleration()
                    .withKey("node-role.kubernetes.io/master")
                    .withOperator("Exists")
                    .withEffect("NoSchedule")
                    .endToleration()
                    .addNewContainer()
                    .withName("traefik")
                    .withImage("traefik:v3.1.0")
                    .withArgs(
                            "--entrypoints.web.address=:80",
                            "--entrypoints.websecure.address=:443",
                            "--entrypoints.websecure.http.tls=true",
                            "--entrypoints.pgsql.address=:5432",
                            "--entrypoints.mysql.address=:3306",
                            "--entrypoints.mongodb.address=:27017",
                            "--entrypoints.redis.address=:6379",
                            "--entrypoints.cassandra.address=:9042",
                            "--entrypoints.oracle.address=:1521",
                            "--entrypoints.mssql.address=:1433",
                            "--providers.kubernetesingress=true",
                            "--providers.kubernetesingress.ingressclass=traefik",
                            "--providers.kubernetescrd=true",
                            "--providers.kubernetescrd.allowcrossnamespace=true",
                            "--accesslog=true"
                    )
                    .addNewPort().withName("web").withContainerPort(80).withHostPort(80).withProtocol("TCP").endPort()
                    .addNewPort().withName("websecure").withContainerPort(443).withHostPort(443).withProtocol("TCP").endPort()
                    .addNewPort().withName("pgsql").withContainerPort(5432).withHostPort(5432).withProtocol("TCP").endPort()
                    .addNewPort().withName("mysql").withContainerPort(3306).withHostPort(3306).withProtocol("TCP").endPort()
                    .addNewPort().withName("mongodb").withContainerPort(27017).withHostPort(27017).withProtocol("TCP").endPort()
                    .addNewPort().withName("redis").withContainerPort(6379).withHostPort(6379).withProtocol("TCP").endPort()
                    .addNewPort().withName("cassandra").withContainerPort(9042).withHostPort(9042).withProtocol("TCP").endPort()
                    .addNewPort().withName("oracle").withContainerPort(1521).withHostPort(1521).withProtocol("TCP").endPort()
                    .addNewPort().withName("mssql").withContainerPort(1433).withHostPort(1433).withProtocol("TCP").endPort()
                    .endContainer()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().daemonSets().inNamespace("a8s-system").resource(traefikDs).serverSideApply();

            // Also expose Traefik via a LoadBalancer Service so managed K8s clusters (KCloud/EKS/GKE/AKS)
            // auto-provision a public IP for 80/443, while self-managed VMs continue using hostPort 80/443.
            Service traefikSvc = new ServiceBuilder()
                    .withNewMetadata()
                    .withName("traefik-ingress")
                    .withNamespace("a8s-system")
                    .withLabels(labels)
                    .endMetadata()
                    .withNewSpec()
                    .withType("LoadBalancer")
                    .withSelector(Map.of("app.kubernetes.io/name", "traefik-ingress"))
                    .addNewPort().withName("web").withPort(80).withTargetPort(new IntOrString(80)).withProtocol("TCP").endPort()
                    .addNewPort().withName("websecure").withPort(443).withTargetPort(new IntOrString(443)).withProtocol("TCP").endPort()
                    .addNewPort().withName("pgsql").withPort(5432).withTargetPort(new IntOrString(5432)).withProtocol("TCP").endPort()
                    .addNewPort().withName("mysql").withPort(3306).withTargetPort(new IntOrString(3306)).withProtocol("TCP").endPort()
                    .addNewPort().withName("mongodb").withPort(27017).withTargetPort(new IntOrString(27017)).withProtocol("TCP").endPort()
                    .addNewPort().withName("redis").withPort(6379).withTargetPort(new IntOrString(6379)).withProtocol("TCP").endPort()
                    .addNewPort().withName("cassandra").withPort(9042).withTargetPort(new IntOrString(9042)).withProtocol("TCP").endPort()
                    .addNewPort().withName("oracle").withPort(1521).withTargetPort(new IntOrString(1521)).withProtocol("TCP").endPort()
                    .addNewPort().withName("mssql").withPort(1433).withTargetPort(new IntOrString(1433)).withProtocol("TCP").endPort()
                    .endSpec()
                    .build();
            client.services().inNamespace("a8s-system").resource(traefikSvc).serverSideApply();

            log.info("Successfully provisioned Traefik Ingress Controller (DaemonSet + LoadBalancer Service) into 'a8s-system'");
        } catch (Exception ex) {
            log.warn("Failed provisioning Traefik Ingress Controller: {}", ex.getMessage());
        }
    }

    /**
     * Deploys CloudNativePG operator (CRDs, RBAC, Deployment) into cnpg-system.
     */
    private void deployCloudNativePG(KubernetesClient client) {
        log.info("Deploying CloudNativePG (PostgresOperator) into 'cnpg-system'...");
        try {
            ensureNamespace(client, "cnpg-system");

            // 1. ServiceAccount
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata()
                    .withName("cnpg-manager")
                    .withNamespace("cnpg-system")
                    .endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("cnpg-system").resource(sa).serverSideApply();

            // 2. ClusterRole
            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata()
                    .withName("cnpg-manager")
                    .endMetadata()
                    .addNewRule()
                    .addToApiGroups("", "apps", "batch", "coordination.k8s.io", "policy", "rbac.authorization.k8s.io", "postgresql.cnpg.io", "monitoring.coreos.com", "admissionregistration.k8s.io", "apiextensions.k8s.io")
                    .addToResources("*")
                    .addToVerbs("*")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            // 3. ClusterRoleBinding
            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata()
                    .withName("cnpg-manager")
                    .endMetadata()
                    .withNewRoleRef()
                    .withApiGroup("rbac.authorization.k8s.io")
                    .withKind("ClusterRole")
                    .withName("cnpg-manager")
                    .endRoleRef()
                    .addNewSubject()
                    .withKind("ServiceAccount")
                    .withName("cnpg-manager")
                    .withNamespace("cnpg-system")
                    .endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            // 4. CloudNativePG CRD: clusters.postgresql.cnpg.io
            ensureCloudNativePgCrd(client);

            // 5. cnpg-controller-manager-config ConfigMap (REQUIRED at startup — operator reads this on init)
            ConfigMap cfgMap = new ConfigMapBuilder()
                    .withNewMetadata()
                    .withName("cnpg-controller-manager-config")
                    .withNamespace("cnpg-system")
                    .endMetadata()
                    .build();
            client.configMaps().inNamespace("cnpg-system").resource(cfgMap).serverSideApply();

            // 6. Webhook Service (cnpg-webhook-service) — required for CNPG's internal PKI/TLS setup
            Service webhookSvc = new ServiceBuilder()
                    .withNewMetadata()
                    .withName("cnpg-webhook-service")
                    .withNamespace("cnpg-system")
                    .endMetadata()
                    .withNewSpec()
                    .addNewPort()
                    .withName("webhook")
                    .withPort(443)
                    .withTargetPort(new IntOrString(9443))
                    .endPort()
                    .withSelector(Map.of("app.kubernetes.io/name", "cloudnative-pg"))
                    .endSpec()
                    .build();
            client.services().inNamespace("cnpg-system").resource(webhookSvc).serverSideApply();

            // 8. MutatingWebhookConfiguration — empty placeholder; CNPG's PKI manager injects the CA bundle
            MutatingWebhookConfiguration mwc = new MutatingWebhookConfigurationBuilder()
                    .withNewMetadata()
                    .withName("cnpg-mutating-webhook-configuration")
                    .endMetadata()
                    .build();
            client.admissionRegistration().v1().mutatingWebhookConfigurations().resource(mwc).serverSideApply();

            // 9. ValidatingWebhookConfiguration — empty placeholder; CNPG's PKI manager injects the CA bundle
            ValidatingWebhookConfiguration vwc = new ValidatingWebhookConfigurationBuilder()
                    .withNewMetadata()
                    .withName("cnpg-validating-webhook-configuration")
                    .endMetadata()
                    .build();
            client.admissionRegistration().v1().validatingWebhookConfigurations().resource(vwc).serverSideApply();

            // 10. Deployment — mounts cnpg-webhook-cert Secret at the path CNPG's PKI expects:
            //     /run/secrets/cnpg.io/webhook  (default webhookCertDir when flag is empty)
            //     CNPG writes certs there, kubelet syncs the Secret volume, then CNPG runs stably.
            Map<String, String> labels = Map.of("app.kubernetes.io/name", "cloudnative-pg", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment dep = new DeploymentBuilder()
                    .withNewMetadata()
                    .withName("cnpg-controller-manager")
                    .withNamespace("cnpg-system")
                    .withLabels(labels)
                    .endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("cnpg-manager")
                    .addNewContainer()
                    .withName("manager")
                    .withImage("ghcr.io/cloudnative-pg/cloudnative-pg:1.22.1")
                    .withCommand("/manager")
                    .withArgs("controller", "--leader-elect=false",
                            "--config-map-name=cnpg-controller-manager-config",
                            "--webhook-port=9443")
                    .addNewPort().withName("metrics").withContainerPort(8080).endPort()
                    .addNewPort().withName("webhook").withContainerPort(9443).endPort()
                    .addNewEnv().withName("OPERATOR_NAME").withValue("cnpg-controller-manager").endEnv()
                    .addNewEnv().withName("OPERATOR_IMAGE_NAME").withValue("ghcr.io/cloudnative-pg/cloudnative-pg:1.22.1").endEnv()
                    .addNewEnv()
                    .withName("OPERATOR_NAMESPACE")
                    .withNewValueFrom().withNewFieldRef().withFieldPath("metadata.namespace").endFieldRef().endValueFrom()
                    .endEnv()
                    .addNewEnv()
                    .withName("POD_NAME")
                    .withNewValueFrom().withNewFieldRef().withFieldPath("metadata.name").endFieldRef().endValueFrom()
                    .endEnv()
                    .addNewVolumeMount()
                    .withName("webhook-cert")
                    .withMountPath("/run/secrets/cnpg.io/webhook")
                    .withReadOnly(true)
                    .endVolumeMount()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("100m"))
                    .addToRequests("memory", new Quantity("128Mi"))
                    .addToLimits("cpu", new Quantity("500m"))
                    .addToLimits("memory", new Quantity("512Mi"))
                    .endResources()
                    .endContainer()
                    .addNewVolume()
                    .withName("webhook-cert")
                    .withNewSecret()
                    .withSecretName("cnpg-webhook-cert")
                    .withOptional(true)
                    .endSecret()
                    .endVolume()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("cnpg-system").resource(dep).serverSideApply();

            log.info("Successfully deployed CloudNativePG operator into 'cnpg-system'");
        } catch (Exception ex) {
            log.warn("Failed deploying CloudNativePG: {}", ex.getMessage());
        }
    }

    /** Every other type A8S registers lives in a namespace, "clusters.postgresql.cnpg.io" included. */
    private static final Set<String> CLUSTER_SCOPED_CRDS = Set.of("clusterissuers.cert-manager.io");

    /**
     * Earlier versions registered PostgreSQL clusters for the whole Kubernetes cluster instead of per namespace,
     * so none could be created in a workspace. The scope of a CRD cannot be changed, only recreated, and that
     * deletes every resource of the type, so this happens only while there are none.
     */
    private void repairPostgresScope(KubernetesClient client) {
        final String name = "clusters.postgresql.cnpg.io";
        try {
            var resource = client.apiextensions().v1().customResourceDefinitions().withName(name);
            CustomResourceDefinition crd = resource.get();
            if (crd == null || !"Cluster".equals(crd.getSpec().getScope())
                    || ClusterToolCleaner.ownerOf(crd) != ClusterToolCleaner.Owner.A8S) {
                return;
            }
            var type = new io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext.Builder()
                    .withGroup("postgresql.cnpg.io").withVersion("v1").withKind("Cluster").withPlural("clusters")
                    .withNamespaced(false).build();
            if (!client.genericKubernetesResources(type).list().getItems().isEmpty()) {
                log.warn("'{}' has the wrong scope but is in use, so it was not repaired.", name);
                return;
            }
            log.info("Recreating '{}' with the right scope.", name);
            resource.delete();
            for (int i = 0; i < 30 && resource.get() != null; i++) {
                Thread.sleep(300);
            }
            // The operator remembers the old scope until it restarts; the bootstrap deploys it again next.
            client.apps().deployments().inNamespace("cnpg-system").withName("cnpg-controller-manager").delete();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.warn("Could not repair '{}': {}", name, ex.getMessage());
        }
    }

    private void ensureCloudNativePgCrd(KubernetesClient client) {
        ensureCrd(client, "clusters.postgresql.cnpg.io", "postgresql.cnpg.io", "Cluster", "clusters", "cluster", "v1");
        ensureCrd(client, "backups.postgresql.cnpg.io", "postgresql.cnpg.io", "Backup", "backups", "backup", "v1");
        ensureCrd(client, "poolers.postgresql.cnpg.io", "postgresql.cnpg.io", "Pooler", "poolers", "pooler", "v1");
        ensureCrd(client, "scheduledbackups.postgresql.cnpg.io", "postgresql.cnpg.io", "ScheduledBackup", "scheduledbackups", "scheduledbackup", "v1");
    }

    private void ensureCrd(KubernetesClient client, String crdName, String group, String kind, String plural, String singular, String... versions) {
        try {
            var existing = client.apiextensions().v1().customResourceDefinitions().withName(crdName).get();
            if (existing != null) {
                // If the CRD is currently terminating from a prior delete, wait for it to fully delete
                if (existing.getMetadata() != null && existing.getMetadata().getDeletionTimestamp() != null) {
                    for (int i = 0; i < 30; i++) {
                        if (client.apiextensions().v1().customResourceDefinitions().withName(crdName).get() == null) {
                            break;
                        }
                        try { Thread.sleep(300); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    }
                } else if (existing.getStatus() != null && existing.getStatus().getConditions() != null) {
                    boolean established = existing.getStatus().getConditions().stream()
                            .anyMatch(cond -> "Established".equalsIgnoreCase(cond.getType()) && "True".equalsIgnoreCase(cond.getStatus()));
                    if (established) {
                        return;
                    }
                }
            }
            var specBuilder = new io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionSpecBuilder()
                    .withGroup(group)
                    .withNewNames()
                    .withKind(kind)
                    .withPlural(plural)
                    .withSingular(singular)
                    .endNames()
                    .withScope(CLUSTER_SCOPED_CRDS.contains(crdName) ? "Cluster" : "Namespaced");
            for (int i = 0; i < versions.length; i++) {
                String v = versions[i];
                boolean isStorage = (i == versions.length - 1);
                specBuilder.addNewVersion()
                        .withName(v)
                        .withServed(true)
                        .withStorage(isStorage)
                        .withNewSubresources()
                        .withNewStatus()
                        .endStatus()
                        .endSubresources()
                        .withNewSchema()
                        .withNewOpenAPIV3Schema()
                        .withType("object")
                        .withXKubernetesPreserveUnknownFields(true)
                        .endOpenAPIV3Schema()
                        .endSchema()
                        .endVersion();
            }
            CustomResourceDefinition crd = new CustomResourceDefinitionBuilder()
                    .withNewMetadata().withName(crdName).endMetadata()
                    .withSpec(specBuilder.build())
                    .build();
            client.apiextensions().v1().customResourceDefinitions().resource(crd).serverSideApply();
            log.info("Registered CustomResourceDefinition '{}'", crdName);

            // Wait for kube-apiserver discovery to mark the CRD Established so operators don't crash on initial discovery
            for (int attempt = 0; attempt < 25; attempt++) {
                var current = client.apiextensions().v1().customResourceDefinitions().withName(crdName).get();
                if (current != null && current.getStatus() != null && current.getStatus().getConditions() != null) {
                    boolean established = current.getStatus().getConditions().stream()
                            .anyMatch(cond -> "Established".equalsIgnoreCase(cond.getType()) && "True".equalsIgnoreCase(cond.getStatus()));
                    if (established) {
                        break;
                    }
                }
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } catch (Exception ex) {
            log.warn("Could not register CRD '{}': {}", crdName, ex.getMessage());
        }
    }

    /**
     * Deploys Redis Operator into databases namespace.
     */
    private void deployRedisOperator(KubernetesClient client) {
        log.info("Deploying Redis Operator into 'databases'...");
        try {
            ensureNamespace(client, "databases");

            // CRDs: redis.redis.opstreelabs.in (supports both Redis standalone/a8s-dbaas and RedisCluster/ab-cluster)
            ensureCrd(client, "redises.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "Redis", "redises", "redis", "v1beta2");
            ensureCrd(client, "redisclusters.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "RedisCluster", "redisclusters", "rediscluster", "v1beta2");
            ensureCrd(client, "redisreplications.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "RedisReplication", "redisreplications", "redisreplication", "v1beta2");
            ensureCrd(client, "redissentinels.redis.redis.opstreelabs.in", "redis.redis.opstreelabs.in", "RedisSentinel", "redissentinels", "redissentinel", "v1beta2");

            // ServiceAccount
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("redis-operator").withNamespace("databases").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("databases").resource(sa).serverSideApply();

            // ClusterRole
            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("redis-operator").endMetadata()
                    .addNewRule()
                    .addToApiGroups("", "apps", "batch", "coordination.k8s.io", "policy", "rbac.authorization.k8s.io", "redis.redis.opstreelabs.in", "redis.opstreelabs.in")
                    .addToResources("*")
                    .addToVerbs("*")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            // ClusterRoleBinding
            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("redis-operator").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("redis-operator").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("redis-operator").withNamespace("databases").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            // Deployment: redis-operator (v0.24.0 matching ab-cluster/install-operators.sh)
            Map<String, String> labels = Map.of("app.kubernetes.io/name", "redis-operator", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment dep = new DeploymentBuilder()
                    .withNewMetadata().withName("redis-operator").withNamespace("databases").withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("redis-operator")
                    .addNewContainer()
                    .withName("redis-operator")
                    .withImage("quay.io/opstree/redis-operator:v0.24.0")
                    // it starts a helper of itself in every Redis pod, and would take "latest" for that
                    .addNewEnv().withName("OPERATOR_IMAGE").withValue("quay.io/opstree/redis-operator:v0.24.0").endEnv()
                    .withArgs("--enable-webhooks=false", "--feature-gates=GenerateConfigInInitContainer=true")
                    .endContainer()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("databases").resource(dep).serverSideApply();
            log.info("Successfully deployed Redis Operator into 'databases'");
        } catch (Exception ex) {
            log.warn("Failed deploying Redis Operator: {}", ex.getMessage());
        }
    }

    /**
     * Deploys Percona Server for MongoDB (PSMDB) Operator into databases namespace.
     */
    private void deployMongoPsmdbOperator(KubernetesClient client) {
        log.info("Deploying Percona MongoDB Operator into 'databases'...");
        try {
            ensureNamespace(client, "databases");

            // CRDs for PSMDB
            ensureCrd(client, "perconaservermongodbs.psmdb.percona.com", "psmdb.percona.com", "PerconaServerMongoDB", "perconaservermongodbs", "perconaservermongodb", "v1", "v1-15-0");
            ensureCrd(client, "perconaservermongodbbackups.psmdb.percona.com", "psmdb.percona.com", "PerconaServerMongoDBBackup", "perconaservermongodbbackups", "perconaservermongodbbackup", "v1", "v1-15-0");
            ensureCrd(client, "perconaservermongodbrestores.psmdb.percona.com", "psmdb.percona.com", "PerconaServerMongoDBRestore", "perconaservermongodbrestores", "perconaservermongodbrestore", "v1", "v1-15-0");

            // ServiceAccount
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("percona-server-mongodb-operator").withNamespace("databases").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("databases").resource(sa).serverSideApply();

            // ClusterRole
            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("percona-server-mongodb-operator").endMetadata()
                    .addNewRule()
                    .addToApiGroups("*", "")
                    .addToResources("*")
                    .addToVerbs("*")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            // ClusterRoleBinding
            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("percona-server-mongodb-operator").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("percona-server-mongodb-operator").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("percona-server-mongodb-operator").withNamespace("databases").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            // Deployment: percona-server-mongodb-operator
            Map<String, String> labels = Map.of("app.kubernetes.io/name", "percona-server-mongodb-operator", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment dep = new DeploymentBuilder()
                    .withNewMetadata().withName("percona-server-mongodb-operator").withNamespace("databases").withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("percona-server-mongodb-operator")
                    .addNewContainer()
                    .withName("percona-server-mongodb-operator")
                    .withImage("percona/percona-server-mongodb-operator:1.22.0")
                    .withCommand("/usr/local/bin/percona-server-mongodb-operator")
                    // every namespace: databases live in the namespace of their workspace, not next to the operator
                    .addNewEnv().withName("WATCH_NAMESPACE").withValue("").endEnv()
                    .addNewEnv().withName("OPERATOR_NAME").withValue("percona-server-mongodb-operator").endEnv()
                    .addNewEnv()
                    .withName("POD_NAME")
                    .withNewValueFrom().withNewFieldRef().withFieldPath("metadata.name").endFieldRef().endValueFrom()
                    .endEnv()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("100m"))
                    .addToRequests("memory", new Quantity("128Mi"))
                    .addToLimits("cpu", new Quantity("500m"))
                    .addToLimits("memory", new Quantity("512Mi"))
                    .endResources()
                    .endContainer()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("databases").resource(dep).serverSideApply();
            log.info("Successfully deployed Percona MongoDB Operator into 'databases'");
        } catch (Exception ex) {
            log.warn("Failed deploying Percona MongoDB Operator: {}", ex.getMessage());
        }
    }

    /**
     * Deploys Percona XtraDB Cluster (MySQL) Operator into databases namespace.
     */
    private void deployMysqlPxcOperator(KubernetesClient client) {
        log.info("Deploying Percona MySQL (PXC) Operator into 'databases'...");
        try {
            ensureNamespace(client, "databases");

            // CRDs for PXC
            ensureCrd(client, "perconaxtradbclusters.pxc.percona.com", "pxc.percona.com", "PerconaXtraDBCluster", "perconaxtradbclusters", "perconaxtradbcluster", "v1");
            ensureCrd(client, "perconaxtradbclusterbackups.pxc.percona.com", "pxc.percona.com", "PerconaXtraDBClusterBackup", "perconaxtradbclusterbackups", "perconaxtradbclusterbackup", "v1");
            ensureCrd(client, "perconaxtradbclusterrestores.pxc.percona.com", "pxc.percona.com", "PerconaXtraDBClusterRestore", "perconaxtradbclusterrestores", "perconaxtradbclusterrestore", "v1");

            // ServiceAccount
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("percona-xtradb-cluster-operator").withNamespace("databases").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("databases").resource(sa).serverSideApply();

            // ClusterRole
            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("percona-xtradb-cluster-operator").endMetadata()
                    .addNewRule()
                    .addToApiGroups("*", "")
                    .addToResources("*")
                    .addToVerbs("*")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            // ClusterRoleBinding
            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("percona-xtradb-cluster-operator").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("percona-xtradb-cluster-operator").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("percona-xtradb-cluster-operator").withNamespace("databases").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            // Deployment: percona-xtradb-cluster-operator
            Map<String, String> labels = Map.of("app.kubernetes.io/name", "percona-xtradb-cluster-operator", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment dep = new DeploymentBuilder()
                    .withNewMetadata().withName("percona-xtradb-cluster-operator").withNamespace("databases").withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("percona-xtradb-cluster-operator")
                    .addNewContainer()
                    .withName("percona-xtradb-cluster-operator")
                    .withImage("percona/percona-xtradb-cluster-operator:1.14.0")
                    .withCommand("/usr/local/bin/percona-xtradb-cluster-operator")
                    .addNewEnv().withName("WATCH_NAMESPACE").withValue("").endEnv()
                    .addNewEnv().withName("OPERATOR_NAME").withValue("percona-xtradb-cluster-operator").endEnv()
                    .addNewEnv()
                    .withName("POD_NAME")
                    .withNewValueFrom().withNewFieldRef().withFieldPath("metadata.name").endFieldRef().endValueFrom()
                    .endEnv()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("100m"))
                    .addToRequests("memory", new Quantity("128Mi"))
                    .addToLimits("cpu", new Quantity("500m"))
                    .addToLimits("memory", new Quantity("512Mi"))
                    .endResources()
                    .endContainer()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("databases").resource(dep).serverSideApply();
            log.info("Successfully deployed Percona MySQL (PXC) Operator into 'databases'");
        } catch (Exception ex) {
            log.warn("Failed deploying Percona MySQL Operator: {}", ex.getMessage());
        }
    }

    /**
     * Deploys cert-manager controller + CRDs into cert-manager namespace (required by K8ssandra & DB TLS).
     */
    private void ensureCertManager(KubernetesClient client) {
        if (client.apiextensions().v1().customResourceDefinitions().withName("certificates.cert-manager.io").get() != null
                && client.apps().deployments().inNamespace("cert-manager").withName("cert-manager").get() != null) {
            return;
        }
        log.info("Deploying cert-manager v1.15.3 into 'cert-manager'...");
        try {
            ensureNamespace(client, "cert-manager");

            ensureCrd(client, "certificates.cert-manager.io", "cert-manager.io", "Certificate", "certificates", "certificate", "v1");
            ensureCrd(client, "certificaterequests.cert-manager.io", "cert-manager.io", "CertificateRequest", "certificaterequests", "certificaterequest", "v1");
            ensureCrd(client, "issuers.cert-manager.io", "cert-manager.io", "Issuer", "issuers", "issuer", "v1");
            ensureCrd(client, "clusterissuers.cert-manager.io", "cert-manager.io", "ClusterIssuer", "clusterissuers", "clusterissuer", "v1");
            ensureCrd(client, "orders.acme.cert-manager.io", "acme.cert-manager.io", "Order", "orders", "order", "v1");
            ensureCrd(client, "challenges.acme.cert-manager.io", "acme.cert-manager.io", "Challenge", "challenges", "challenge", "v1");

            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("cert-manager").withNamespace("cert-manager").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("cert-manager").resource(sa).serverSideApply();

            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("cert-manager").endMetadata()
                    .addNewRule()
                    .addToApiGroups("*", "")
                    .addToResources("*")
                    .addToVerbs("*")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("cert-manager").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("cert-manager").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("cert-manager").withNamespace("cert-manager").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            Map<String, String> labels = Map.of("app.kubernetes.io/name", "cert-manager", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment dep = new DeploymentBuilder()
                    .withNewMetadata().withName("cert-manager").withNamespace("cert-manager").withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("cert-manager")
                    .addNewContainer()
                    .withName("cert-manager-controller")
                    .withImage("quay.io/jetstack/cert-manager-controller:v1.15.3")
                    .withArgs("--v=2", "--cluster-resource-namespace=cert-manager", "--leader-election-namespace=cert-manager")
                    .addNewEnv()
                    .withName("POD_NAMESPACE")
                    .withNewValueFrom().withNewFieldRef().withFieldPath("metadata.namespace").endFieldRef().endValueFrom()
                    .endEnv()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("50m"))
                    .addToRequests("memory", new Quantity("128Mi"))
                    .addToLimits("cpu", new Quantity("250m"))
                    .addToLimits("memory", new Quantity("256Mi"))
                    .endResources()
                    .endContainer()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("cert-manager").resource(dep).serverSideApply();
            log.info("Successfully deployed cert-manager into 'cert-manager'");
        } catch (Exception ex) {
            log.warn("Failed deploying cert-manager: {}", ex.getMessage());
        }
    }

    /**
     * Deploys K8ssandra Operator + cass-operator into databases namespace for Cassandra clusters.
     */
    private void deployK8ssandraOperator(KubernetesClient client, Map<String, String> owned) {
        log.info("Deploying K8ssandra (Cassandra) Operator into 'databases'...");
        try {
            if (!owned.containsKey(OwnerTools.CERT_MANAGER)) ensureCertManager(client);
            ensureNamespace(client, "databases");

            // CRDs for K8ssandra, Cass-Operator, Medusa, Reaper, Stargate, Control
            ensureCrd(client, "k8ssandraclusters.k8ssandra.io", "k8ssandra.io", "K8ssandraCluster", "k8ssandraclusters", "k8ssandracluster", "v1alpha1");
            ensureCrd(client, "cassandradatacenters.cassandra.datastax.com", "cassandra.datastax.com", "CassandraDatacenter", "cassandradatacenters", "cassandradatacenter", "v1beta1");
            ensureCrd(client, "cassandrabackups.medusa.k8ssandra.io", "medusa.k8ssandra.io", "CassandraBackup", "cassandrabackups", "cassandrabackup", "v1alpha1");
            ensureCrd(client, "medusabackups.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaBackup", "medusabackups", "medusabackup", "v1alpha1");
            ensureCrd(client, "medusabackupschedules.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaBackupSchedule", "medusabackupschedules", "medusabackupschedule", "v1alpha1");
            ensureCrd(client, "medusarestores.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaRestore", "medusarestores", "medusarestore", "v1alpha1");
            ensureCrd(client, "medusatasks.medusa.k8ssandra.io", "medusa.k8ssandra.io", "MedusaTask", "medusatasks", "medusatask", "v1alpha1");
            ensureCrd(client, "reapers.reaper.k8ssandra.io", "reaper.k8ssandra.io", "Reaper", "reapers", "reaper", "v1alpha1");
            ensureCrd(client, "stargates.stargate.k8ssandra.io", "stargate.k8ssandra.io", "Stargate", "stargates", "stargate", "v1alpha1");
            ensureCrd(client, "cassandratasks.control.k8ssandra.io", "control.k8ssandra.io", "CassandraTask", "cassandratasks", "cassandratask", "v1alpha1");
            ensureCrd(client, "k8ssandratasks.control.k8ssandra.io", "control.k8ssandra.io", "K8ssandraTask", "k8ssandratasks", "k8ssandratask", "v1alpha1");

            // 1. k8ssandra-operator RBAC & Deployment
            ServiceAccount k8ssSa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("k8ssandra-operator").withNamespace("databases").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("databases").resource(k8ssSa).serverSideApply();

            ClusterRole k8ssCr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("k8ssandra-operator").endMetadata()
                    .addNewRule()
                    .addToApiGroups("*", "")
                    .addToResources("*")
                    .addToVerbs("*")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(k8ssCr).serverSideApply();

            ClusterRoleBinding k8ssCrb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("k8ssandra-operator").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("k8ssandra-operator").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("k8ssandra-operator").withNamespace("databases").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(k8ssCrb).serverSideApply();

            Map<String, String> k8ssLabels = Map.of("app.kubernetes.io/name", "k8ssandra-operator", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment k8ssDep = new DeploymentBuilder()
                    .withNewMetadata().withName("k8ssandra-operator").withNamespace("databases").withLabels(k8ssLabels).endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(k8ssLabels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(k8ssLabels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("k8ssandra-operator")
                    .addNewInitContainer()
                    .withName("generate-webhook-cert")
                    .withImage("alpine/openssl:3.3.2")
                    .withCommand("sh", "-c", "openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/k8s-webhook-server/serving-certs/tls.key -out /tmp/k8s-webhook-server/serving-certs/tls.crt -days 3650 -subj '/CN=k8ssandra-operator-webhook-service.databases.svc' && chmod 644 /tmp/k8s-webhook-server/serving-certs/tls.key /tmp/k8s-webhook-server/serving-certs/tls.crt")
                    .addNewVolumeMount()
                    .withName("webhook-cert")
                    .withMountPath("/tmp/k8s-webhook-server/serving-certs")
                    .endVolumeMount()
                    .endInitContainer()
                    .addNewContainer()
                    .withName("k8ssandra-operator")
                    .withImage("cr.k8ssandra.io/k8ssandra/k8ssandra-operator:v1.14.0")
                    .addNewEnv().withName("WATCH_NAMESPACE").withValue("").endEnv()
                    // Without it the operator ignores every Cassandra cluster and leaves them to another Kubernetes cluster.
                    .addNewEnv().withName("K8SSANDRA_CONTROL_PLANE").withValue("true").endEnv()
                    .addNewVolumeMount()
                    .withName("webhook-cert")
                    .withMountPath("/tmp/k8s-webhook-server/serving-certs")
                    .withReadOnly(true)
                    .endVolumeMount()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("100m"))
                    .addToRequests("memory", new Quantity("128Mi"))
                    .addToLimits("cpu", new Quantity("500m"))
                    .addToLimits("memory", new Quantity("512Mi"))
                    .endResources()
                    .endContainer()
                    .addNewVolume()
                    .withName("webhook-cert")
                    .withNewEmptyDir().endEmptyDir()
                    .endVolume()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("databases").resource(k8ssDep).serverSideApply();

            // 2. cass-operator RBAC & Deployment (reconciles CassandraDatacenter created by k8ssandra-operator)
            ServiceAccount cassSa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("cass-operator").withNamespace("databases").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("databases").resource(cassSa).serverSideApply();

            ClusterRole cassCr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("cass-operator").endMetadata()
                    .addNewRule()
                    .addToApiGroups("*", "")
                    .addToResources("*")
                    .addToVerbs("*")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cassCr).serverSideApply();

            ClusterRoleBinding cassCrb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("cass-operator").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("cass-operator").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("cass-operator").withNamespace("databases").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(cassCrb).serverSideApply();

            // Without a list of images the operator stops at the first Cassandra database.
            client.configMaps().inNamespace("databases").resource(new ConfigMapBuilder()
                    .withNewMetadata().withName("cass-operator-config").withNamespace("databases")
                    .addToLabels("app.kubernetes.io/part-of", "a8s-platform").endMetadata()
                    .addToData("controller_manager_config.yaml", """
                            apiVersion: config.k8ssandra.io/v1beta1
                            kind: OperatorConfig
                            metadata:
                              name: operator-config
                            health:
                              healthProbeBindAddress: :8081
                            metrics:
                              bindAddress: :8080
                            webhook:
                              port: 9443
                            leaderElection:
                              leaderElect: false
                            imageConfigFile: /configs/image_config.yaml
                            """)
                    .addToData("image_config.yaml", """
                            apiVersion: config.k8ssandra.io/v1beta1
                            kind: ImageConfig
                            metadata:
                              name: image-config
                            images:
                              system-logger: cr.k8ssandra.io/k8ssandra/system-logger:v1.19.0
                              config-builder: cr.dtsx.io/datastax/cass-config-builder:1.0-ubi8
                              k8ssandra-client: cr.k8ssandra.io/k8ssandra/k8ssandra-client:v0.2.2
                            defaults:
                              cassandra:
                                repository: cr.k8ssandra.io/k8ssandra/cass-management-api
                            """)
                    .build()).serverSideApply();

            Map<String, String> cassLabels = Map.of("app.kubernetes.io/name", "cass-operator", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment cassDep = new DeploymentBuilder()
                    .withNewMetadata().withName("cass-operator").withNamespace("databases").withLabels(cassLabels).endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(cassLabels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(cassLabels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("cass-operator")
                    .addNewInitContainer()
                    .withName("generate-webhook-cert")
                    .withImage("alpine/openssl:3.3.2")
                    .withCommand("sh", "-c", "openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/k8s-webhook-server/serving-certs/tls.key -out /tmp/k8s-webhook-server/serving-certs/tls.crt -days 3650 -subj '/CN=cass-operator-webhook-service.databases.svc' && chmod 644 /tmp/k8s-webhook-server/serving-certs/tls.key /tmp/k8s-webhook-server/serving-certs/tls.crt")
                    .addNewVolumeMount()
                    .withName("webhook-cert")
                    .withMountPath("/tmp/k8s-webhook-server/serving-certs")
                    .endVolumeMount()
                    .endInitContainer()
                    .addNewContainer()
                    .withName("cass-operator")
                    .withImage("cr.k8ssandra.io/k8ssandra/cass-operator:v1.19.0")
                    .withArgs("--config=/configs/controller_manager_config.yaml")
                    .addNewEnv().withName("WATCH_NAMESPACE").withValue("").endEnv()
                    .addNewVolumeMount()
                    .withName("config")
                    .withMountPath("/configs")
                    .withReadOnly(true)
                    .endVolumeMount()
                    .addNewVolumeMount()
                    .withName("webhook-cert")
                    .withMountPath("/tmp/k8s-webhook-server/serving-certs")
                    .withReadOnly(true)
                    .endVolumeMount()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("100m"))
                    .addToRequests("memory", new Quantity("128Mi"))
                    .addToLimits("cpu", new Quantity("500m"))
                    .addToLimits("memory", new Quantity("512Mi"))
                    .endResources()
                    .endContainer()
                    .addNewVolume()
                    .withName("config")
                    .withNewConfigMap().withName("cass-operator-config").endConfigMap()
                    .endVolume()
                    .addNewVolume()
                    .withName("webhook-cert")
                    .withNewEmptyDir().endEmptyDir()
                    .endVolume()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("databases").resource(cassDep).serverSideApply();

            log.info("Successfully deployed K8ssandra + cass-operator into 'databases'");
        } catch (Exception ex) {
            log.warn("Failed deploying K8ssandra Operator: {}", ex.getMessage());
        }
    }

    /**
     * If no StorageClass exists, creates a default local-path storage class definition.
     */
    private void ensureFallbackStorageClass(KubernetesClient client) {
        try {
            StorageClass fallbackSc = new StorageClassBuilder()
                    .withNewMetadata()
                    .withName("a8s-local-storage")
                    .addToAnnotations("storageclass.kubernetes.io/is-default-class", "true")
                    .endMetadata()
                    .withProvisioner("rancher.io/local-path")
                    .withVolumeBindingMode("WaitForFirstConsumer")
                    .withReclaimPolicy("Delete")
                    .build();
            client.storage().v1().storageClasses().resource(fallbackSc).serverSideApply();
            log.info("Configured fallback default StorageClass 'a8s-local-storage'");
        } catch (Exception e) {
            log.warn("Could not create fallback StorageClass: {}", e.getMessage());
        }
    }

    /**
     * Routes storage provisioning based on the user-selected StorageProvider.
     * Called early in the bootstrap pipeline — before operators that need PVCs.
     */
    private void provisionStorage(KubernetesClient client, ClusterAggregate cluster, Map<String, String> owned) {
        StorageProvider sp = cluster.getStorageProvider();
        if (sp == null) sp = StorageProvider.LOCAL_STORAGE;

        switch (sp) {
            case LONGHORN -> {
                if (owned.containsKey(OwnerTools.LONGHORN)) return; // installing over it would reset the owner's settings
                log.info("StorageProvider=LONGHORN — deploying Longhorn v1.13.0 into cluster '{}'", cluster.getName());
                deployLonghorn(client, cluster);
            }
            case LOCAL_STORAGE -> {
                log.info("StorageProvider=LOCAL_STORAGE — deploying local-path provisioner + fallback StorageClass into cluster '{}'", cluster.getName());
                if (!owned.containsKey(OwnerTools.LOCAL_PATH)) deployLocalPathProvisioner(client);
                ensureFallbackStorageClass(client);
            }
        }
    }

    /**
     * Checks that the 'helm' binary is available on PATH before attempting any Helm operations.
     * Throws IllegalStateException with a clear install guide if helm is not found.
     */
    private void ensureHelmInstalled() throws Exception {
        try {
            ProcessBuilder pb = new ProcessBuilder("helm", "version", "--short");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            int code = p.waitFor();
            if (code == 0) {
                log.info("Helm is available: {}", out);
                return;
            }
        } catch (Exception ignored) {}
        throw new IllegalStateException(
                "Helm CLI is not installed or not on PATH. " +
                "Please install Helm first:\n" +
                "  Windows : winget install Helm.Helm\n" +
                "  Linux   : curl https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-3 | bash\n" +
                "  macOS   : brew install helm\n" +
                "Then restart A8sClusterMainApplication and retry the bootstrap.");
    }

    /**
     * Deploys Longhorn v1.13.0 via Helm CLI (helm install).
     * Checks helm is installed first, then runs helm repo add + helm repo update + helm upgrade --install,
     * then sets 'longhorn' as the default StorageClass and creates the UI Ingress.
     */
    /**
     * Runs a temporary privileged DaemonSet on all Linux nodes to detect each node's package manager
     * (apt-get / dnf / yum / zypper / apk), install open-iscsi + nfs client packages, and start iscsid
     * before Longhorn is deployed. Cleans up the DaemonSet once nodes are ready.
     */
    private void ensureLonghornHostPrerequisites(KubernetesClient client, ClusterAggregate cluster) {
        final String dsName = "a8s-longhorn-prereq-installer";
        final String ns = "longhorn-system";
        final String installScript = """
                nsenter --target 1 --mount --uts --ipc --net --pid -- sh -c '
                  set -e
                  if command -v iscsiadm >/dev/null 2>&1 && (systemctl is-active --quiet iscsid 2>/dev/null || pgrep -x iscsid >/dev/null 2>&1); then
                    echo "[a8s-prereq] iscsiadm and iscsid already active."
                    exit 0
                  fi
                  if command -v apt-get >/dev/null 2>&1; then
                    apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq open-iscsi nfs-common
                    systemctl enable --now iscsid 2>/dev/null || service iscsid start 2>/dev/null || true
                  elif command -v dnf >/dev/null 2>&1; then
                    dnf install -y -q iscsi-initiator-utils nfs-utils
                    systemctl enable --now iscsid 2>/dev/null || true
                  elif command -v yum >/dev/null 2>&1; then
                    yum install -y -q iscsi-initiator-utils nfs-utils
                    systemctl enable --now iscsid 2>/dev/null || true
                  elif command -v zypper >/dev/null 2>&1; then
                    zypper --non-interactive install -y open-iscsi nfs-client
                    systemctl enable --now iscsid 2>/dev/null || true
                  elif command -v apk >/dev/null 2>&1; then
                    apk add --no-cache open-iscsi nfs-utils
                    rc-service iscsid start 2>/dev/null || true
                  else
                    echo "[a8s-prereq] No supported package manager found (immutable OS); skipping."
                  fi
                '
                """;
        try {
            log.info("Ensuring OS-agnostic Longhorn prerequisites (open-iscsi / nfs) on all Linux nodes for cluster '{}'...", cluster.getName());
            DaemonSet ds = new DaemonSetBuilder()
                    .withNewMetadata()
                        .withName(dsName)
                        .withNamespace(ns)
                        .addToLabels("app.kubernetes.io/managed-by", "a8s-platform")
                    .endMetadata()
                    .withNewSpec()
                        .withNewSelector()
                            .addToMatchLabels("app", dsName)
                        .endSelector()
                        .withNewTemplate()
                            .withNewMetadata()
                                .addToLabels("app", dsName)
                            .endMetadata()
                            .withNewSpec()
                                .withHostPID(true)
                                .withHostNetwork(true)
                                .addToNodeSelector("kubernetes.io/os", "linux")
                                .addNewToleration()
                                    .withOperator("Exists")
                                .endToleration()
                                .addNewInitContainer()
                                    .withName("install-iscsi-nfs")
                                    .withImage("alpine:3.20")
                                    .withCommand("sh", "-c", installScript)
                                    .withNewSecurityContext()
                                        .withPrivileged(true)
                                    .endSecurityContext()
                                .endInitContainer()
                                .addNewContainer()
                                    .withName("ready")
                                    .withImage("alpine:3.20")
                                    .withCommand("sh", "-c", "sleep 3600")
                                .endContainer()
                            .endSpec()
                        .endTemplate()
                    .endSpec()
                    .build();

            client.apps().daemonSets().inNamespace(ns).resource(ds).serverSideApply();

            long deadlineMs = System.currentTimeMillis() + 90_000L;
            while (System.currentTimeMillis() < deadlineMs) {
                DaemonSet current = client.apps().daemonSets().inNamespace(ns).withName(dsName).get();
                if (current != null && current.getStatus() != null) {
                    int desired = current.getStatus().getDesiredNumberScheduled() != null
                            ? current.getStatus().getDesiredNumberScheduled() : 0;
                    int ready = current.getStatus().getNumberReady() != null
                            ? current.getStatus().getNumberReady() : 0;
                    if (desired > 0 && ready >= desired) {
                        log.info("Longhorn prerequisites (open-iscsi / nfs) ready on all {}/{} Linux node(s) for cluster '{}'.",
                                ready, desired, cluster.getName());
                        break;
                    }
                }
                Thread.sleep(3000L);
            }
        } catch (Exception ex) {
            log.warn("Could not auto-install Longhorn host prerequisites on cluster '{}': {}",
                    cluster.getName(), ex.getMessage());
        } finally {
            try {
                client.apps().daemonSets().inNamespace(ns).withName(dsName).delete();
            } catch (Exception ignored) {
            }
        }
    }

    private void deployLonghorn(KubernetesClient client, ClusterAggregate cluster) {
        String defaultIngressDomain = cluster.getDefaultIngressDomain();

        try {
            // Ensure longhorn-system namespace
            ensureNamespace(client, "longhorn-system");

            // Automatically ensure open-iscsi & nfs-common/nfs-utils are installed across all Linux nodes
            // (handles minimal Debian/Ubuntu/Rocky/RHEL/SUSE images like KCloud CKS before Longhorn starts).
            ensureLonghornHostPrerequisites(client, cluster);

            boolean useAgentHelm = (cluster.getKubeconfigEncrypted() == null || cluster.getKubeconfigEncrypted().isBlank())
                    && cluster.getId() != null
                    && agentProxyPort.isAgentConnected(cluster.getId());

            if (useAgentHelm) {
                log.info("Dispatching in-cluster HELM_COMMAND (INSTALL longhorn) to a8s-agent for cluster '{}'", cluster.getName());
                AgentProxyPort.HelmCommandResult result = agentProxyPort.executeHelmCommand(
                        cluster.getId(),
                        "INSTALL",
                        "longhorn",
                        "longhorn-system",
                        "longhorn",
                        "https://charts.longhorn.io",
                        "longhorn/longhorn",
                        "1.13.0",
                        "10m"
                );
                if (!result.success()) {
                    throw new IllegalStateException("In-cluster agent Helm install failed: " + result.output());
                }
                if (result.output() != null && !result.output().isBlank()) {
                    log.info("[agent-helm] {}", result.output());
                }
            } else {
                try (HelmKubeconfigContext helmCtx = prepareHelmKubeconfig(cluster, "a8s-kubeconfig-")) {
                    ensureHelmInstalled();
                    runHelmCommand(List.of("helm", "repo", "add", "longhorn", "https://charts.longhorn.io"), List.of(), null);
                    runHelmCommand(List.of("helm", "repo", "update"), List.of(), null);
                    runHelmCommand(
                            List.of("helm", "upgrade", "--install", "longhorn", "longhorn/longhorn",
                                    "--namespace", "longhorn-system",
                                    "--create-namespace",
                                    "--version", "1.13.0",
                                    "--wait",
                                    "--timeout", "10m"),
                            helmCtx.kubeconfigArgs(),
                            null
                    );
                }
            }

            log.info("Longhorn v1.13.0 installed via Helm successfully on cluster '{}'.", cluster.getName());

            // Set 'longhorn' as default StorageClass
            StorageClass longhornSc = client.storage().v1().storageClasses().withName("longhorn").get();
            if (longhornSc != null) {
                List<StorageClass> allSc = client.storage().v1().storageClasses().list().getItems();
                for (StorageClass sc : allSc) {
                    if ("longhorn".equals(sc.getMetadata().getName())) {
                        continue;
                    }
                    Map<String, String> ann = sc.getMetadata().getAnnotations();
                    if (ann != null && "true".equalsIgnoreCase(ann.get("storageclass.kubernetes.io/is-default-class"))) {
                        ann.put("storageclass.kubernetes.io/is-default-class", "false");
                        sc.getMetadata().setManagedFields(null);
                        sc.getMetadata().setResourceVersion(null);
                        client.storage().v1().storageClasses().resource(sc).forceConflicts().serverSideApply();
                    }
                }
                Map<String, String> longhornAnn = longhornSc.getMetadata().getAnnotations();
                if (longhornAnn == null || !"true".equalsIgnoreCase(longhornAnn.get("storageclass.kubernetes.io/is-default-class"))) {
                    if (longhornAnn == null) {
                        longhornAnn = new LinkedHashMap<>();
                        longhornSc.getMetadata().setAnnotations(longhornAnn);
                    }
                    longhornAnn.put("storageclass.kubernetes.io/is-default-class", "true");
                    longhornSc.getMetadata().setManagedFields(null);
                    longhornSc.getMetadata().setResourceVersion(null);
                    client.storage().v1().storageClasses().resource(longhornSc).forceConflicts().serverSideApply();
                }
                log.info("Set 'longhorn' as default StorageClass on cluster '{}'.", cluster.getName());
            }

            if (defaultIngressDomain != null && !defaultIngressDomain.isBlank()) {
                exposeLonghornUI(client, defaultIngressDomain);
            }

        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.warn("Longhorn Helm install interrupted: {}", ie.getMessage());
        } catch (Exception ex) {
            log.error("Failed to deploy Longhorn via Helm on cluster '{}': {}", cluster.getName(), ex.getMessage(), ex);
        }
    }

    /**
     * Prepares --kubeconfig args for Helm CLI (using stored kubeconfig or a temporary local HTTP-to-Agent proxy).
     */
    private HelmKubeconfigContext prepareHelmKubeconfig(ClusterAggregate cluster, String prefix) throws Exception {
        String kubeconfig = cluster.getKubeconfigEncrypted();
        Path kubeconfigFile = null;
        HttpServer helmProxyServer = null;

        if (kubeconfig != null && !kubeconfig.isBlank()) {
            kubeconfigFile = Files.createTempFile(prefix, ".yaml");
            Files.writeString(kubeconfigFile, kubeconfig);
            kubeconfigFile.toFile().deleteOnExit();
        } else if (cluster.getId() != null && agentProxyPort.isAgentConnected(cluster.getId())) {
            helmProxyServer = startHelmAgentProxyServer(cluster.getId());
            int proxyPort = helmProxyServer.getAddress().getPort();
            String proxyKubeconfig = """
                    apiVersion: v1
                    kind: Config
                    clusters:
                    - cluster:
                        server: http://127.0.0.1:%d
                      name: agent-proxy
                    contexts:
                    - context:
                        cluster: agent-proxy
                        user: agent-proxy
                      name: agent-proxy
                    current-context: agent-proxy
                    users:
                    - name: agent-proxy
                      user:
                        token: agent-proxy
                    """.formatted(proxyPort);
            kubeconfigFile = Files.createTempFile("a8s-agent-kubeconfig-", ".yaml");
            Files.writeString(kubeconfigFile, proxyKubeconfig);
            kubeconfigFile.toFile().deleteOnExit();
            log.info("Started temporary local Helm-to-Agent proxy on 127.0.0.1:{} for cluster '{}'", proxyPort, cluster.getName());
        } else {
            // Without --kubeconfig, Helm would use this machine's own Kubernetes connection.
            throw new IllegalStateException("A8S has no connection to cluster '" + cluster.getName() + "': its agent is offline.");
        }

        List<String> args = kubeconfigFile != null
                ? List.of("--kubeconfig", kubeconfigFile.toAbsolutePath().toString())
                : List.of();
        return new HelmKubeconfigContext(args, kubeconfigFile, helmProxyServer);
    }

    private record HelmKubeconfigContext(
            List<String> kubeconfigArgs,
            Path kubeconfigFile,
            HttpServer proxyServer
    ) implements AutoCloseable {
        @Override
        public void close() {
            if (proxyServer != null) {
                try { proxyServer.stop(0); } catch (Exception ignored) {}
            }
            if (kubeconfigFile != null) {
                try { Files.deleteIfExists(kubeconfigFile); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Starts a temporary local HTTP server that bridges Helm CLI Kubernetes API requests
     * through the a8s-agent WebSocket tunnel for clusters in agent mode.
     */
    private HttpServer startHelmAgentProxyServer(UUID clusterId) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            try {
                String rawUri = exchange.getRequestURI().getRawPath();
                String query = exchange.getRequestURI().getRawQuery();
                String fullUri = (rawUri == null || rawUri.isEmpty() ? "/" : rawUri)
                        + (query != null ? "?" + query : "");

                String reqBody = null;
                try (InputStream is = exchange.getRequestBody()) {
                    byte[] bytes = is.readAllBytes();
                    if (bytes.length > 0) {
                        reqBody = new String(bytes, StandardCharsets.UTF_8);
                    }
                }
                String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                AgentProxyPort.K8sApiResponse resp = agentProxyPort.sendApiRequest(
                        clusterId, exchange.getRequestMethod(), fullUri, reqBody, contentType
                );

                byte[] respBytes = resp.body() != null
                        ? resp.body().getBytes(StandardCharsets.UTF_8)
                        : new byte[0];
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(resp.statusCode() > 0 ? resp.statusCode() : 200,
                        respBytes.length == 0 ? -1 : respBytes.length);
                if (respBytes.length > 0) {
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(respBytes);
                    }
                }
            } catch (Exception ex) {
                byte[] err = ("{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"message\":\""
                        + ex.getMessage() + "\",\"code\":502}").getBytes(StandardCharsets.UTF_8);
                try {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(502, err.length);
                    try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
                } catch (Exception ignored) {}
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    /**
     * Runs a helm command, prepending optional kubeconfig args, logging stdout/stderr.
     */
    private void runHelmCommand(List<String> baseCmd, List<String> extraArgs, String workingDir)
            throws Exception {
        List<String> fullCmd = new ArrayList<>(baseCmd);
        fullCmd.addAll(extraArgs);
        log.info("Running: {}", String.join(" ", fullCmd));

        ProcessBuilder pb = new ProcessBuilder(fullCmd);
        pb.redirectErrorStream(true);
        if (workingDir != null) pb.directory(new java.io.File(workingDir));

        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();

        if (output != null && !output.isBlank()) {
            log.info("[helm] {}", output.trim());
        }
        if (exitCode != 0) {
            throw new IllegalStateException("Helm command failed (exit " + exitCode + "): " + String.join(" ", fullCmd) + "\n" + output);
        }
    }

    /**
     * Creates a Traefik IngressRoute (via generic resource) to expose Longhorn UI at longhorn.{ingressDomain}.
     */
    private void exposeLonghornUI(KubernetesClient client, String defaultIngressDomain) {
        try {
            String host = "longhorn." + defaultIngressDomain;
            // Use a standard Kubernetes Ingress (works with Traefik as well)
            var ingress = new io.fabric8.kubernetes.api.model.networking.v1.IngressBuilder()
                    .withNewMetadata()
                    .withName("longhorn-ui-ingress")
                    .withNamespace("longhorn-system")
                    .addToAnnotations("traefik.ingress.kubernetes.io/router.entrypoints", "web")
                    .endMetadata()
                    .withNewSpec()
                    .addNewRule()
                    .withHost(host)
                    .withNewHttp()
                    .addNewPath()
                    .withPath("/")
                    .withPathType("Prefix")
                    .withNewBackend()
                    .withNewService()
                    .withName("longhorn-frontend")
                    .withNewPort().withNumber(80).endPort()
                    .endService()
                    .endBackend()
                    .endPath()
                    .endHttp()
                    .endRule()
                    .endSpec()
                    .build();
            client.network().v1().ingresses().inNamespace("longhorn-system").resource(ingress).serverSideApply();
            log.info("Exposed Longhorn UI at http://{}", host);
        } catch (Exception ex) {
            log.warn("Failed to create Longhorn UI Ingress: {}", ex.getMessage());
        }
    }

    /**
     * Deploys the Rancher Local Path Provisioner from the official manifest.
     * This provides the actual provisioner pod that handles 'rancher.io/local-path' StorageClass requests.
     */
    private void deployLocalPathProvisioner(KubernetesClient client) {
        final String LOCAL_PATH_MANIFEST_URL = "https://raw.githubusercontent.com/rancher/local-path-provisioner/v0.0.30/deploy/local-path-storage.yaml";
        try {
            log.info("Downloading local-path-provisioner v0.0.30 manifest...");
            try (InputStream manifestStream = URI.create(LOCAL_PATH_MANIFEST_URL).toURL().openStream()) {
                client.load(manifestStream).serverSideApply();
            }
            log.info("Successfully deployed local-path-provisioner.");
        } catch (Exception ex) {
            log.warn("Failed to deploy local-path-provisioner (non-fatal, may already exist on K3s): {}", ex.getMessage());
        }
    }

    /**
     * Deploys Grafana Alloy edge shipper and Thanos Sidecar credentials into a8s-system.
     */
    private void deployTelemetryShippers(KubernetesClient client, ClusterAggregate cluster) {
        log.info("Deploying Grafana Alloy edge shipper and Thanos bucket configuration for cluster '{}'", cluster.getName());

        // 1. Ensure kube-state-metrics is running for cluster object metrics
        ensureKubeStateMetrics(client);

        // 2. Thanos Object Store Secret (bucket.yml) for MinIO S3 data lake upload
        String bucketYml = String.format("""
                type: S3
                config:
                  bucket: %s
                  endpoint: %s
                  insecure: false
                  access_key: %s
                  secret_key: %s
                """,
                telemetryProperties.getCentralS3Bucket(),
                telemetryProperties.getCentralS3Endpoint().replace("https://", "").replace("http://", ""),
                telemetryProperties.getS3AccessKey(),
                telemetryProperties.getS3SecretKey()
        );

        Secret thanosSecret = new SecretBuilder()
                .withNewMetadata()
                .withName("thanos-objectstore-config")
                .withNamespace("a8s-system")
                .addToLabels("app.kubernetes.io/part-of", "a8s-platform")
                .endMetadata()
                .withStringData(Map.of("bucket.yml", bucketYml))
                .build();
        client.secrets().inNamespace("a8s-system").resource(thanosSecret).serverSideApply();

        // 3. Grafana Alloy ConfigMap (Logs + PII Redaction + OTLP Traces -> Central OTel Gateway/Kafka + Node Exporter)
        boolean hasCfAccess = telemetryProperties.getCfAccessClientId() != null
                && !telemetryProperties.getCfAccessClientId().isBlank()
                && telemetryProperties.getCfAccessClientSecret() != null
                && !telemetryProperties.getCfAccessClientSecret().isBlank();
        boolean hasOtlpBasicAuth = telemetryProperties.getOtlpAuthUser() != null
                && !telemetryProperties.getOtlpAuthUser().isBlank()
                && telemetryProperties.getOtlpAuthPassword() != null
                && !telemetryProperties.getOtlpAuthPassword().isBlank();
        StringBuilder headersBuilder = new StringBuilder();
        if (hasCfAccess || hasOtlpBasicAuth) {
            headersBuilder.append("    headers = {\n");
            if (hasCfAccess) {
                headersBuilder.append(String.format("      \"CF-Access-Client-Id\"     = \"%s\",\n", telemetryProperties.getCfAccessClientId().trim()));
                headersBuilder.append(String.format("      \"CF-Access-Client-Secret\" = \"%s\",\n", telemetryProperties.getCfAccessClientSecret().trim()));
            }
            if (hasOtlpBasicAuth) {
                String rawCreds = telemetryProperties.getOtlpAuthUser().trim() + ":" + telemetryProperties.getOtlpAuthPassword().trim();
                String encoded = Base64.getEncoder().encodeToString(rawCreds.getBytes(StandardCharsets.UTF_8));
                headersBuilder.append(String.format("      \"Authorization\"            = \"Basic %s\",\n", encoded));
            }
            headersBuilder.append("    }\n");
        }
        String cfHeadersBlock = headersBuilder.toString();

        String remoteWriteBlock = (telemetryProperties.isEnableRemoteWrite()
                && telemetryProperties.getCentralThanosEndpoint() != null
                && !telemetryProperties.getCentralThanosEndpoint().isBlank())
                ? String.format("""

                prometheus.scrape "node_scrape" {
                  targets    = prometheus.exporter.unix.node_metrics.targets
                  forward_to = [prometheus.relabel.cluster_tag.receiver]
                }

                prometheus.scrape "kube_state_metrics" {
                  targets = [
                    { "__address__" = "kube-state-metrics.a8s-system.svc:8080" },
                  ]
                  forward_to = [prometheus.relabel.cluster_tag.receiver]
                }

                prometheus.relabel "cluster_tag" {
                  rule {
                    target_label = "cluster_id"
                    replacement  = "%s"
                  }
                  rule {
                    target_label = "cluster_name"
                    replacement  = "%s"
                  }
                  forward_to = [prometheus.remote_write.central_thanos.receiver]
                }

                prometheus.remote_write "central_thanos" {
                  endpoint {
                    url = "%s/api/v1/receive"
                  }
                }
                """,
                cluster.getId(), cluster.getName(),
                telemetryProperties.getCentralThanosEndpoint().replaceAll("/+$", ""))
                : "";

        String alloyRiverConfig = String.format("""
                // A8S Platform Edge Telemetry Pipeline (Multi-Cluster Central Observability)
                // Dynamically stamped for cluster: %s (%s)

                local.file_match "pod_logs" {
                  path_targets = [
                    {
                      __path__ = "/var/log/pods/*/*/*.log",
                    },
                  ]
                }

                loki.source.file "pod_logs" {
                  targets    = local.file_match.pod_logs.targets
                  forward_to = [loki.process.cluster_stamp.receiver]
                }

                loki.process "cluster_stamp" {
                  stage.drop {
                    source = "filename"
                    expression = ".*alloy.*"
                  }
                  stage.regex {
                    source = "filename"
                    expression = "^/var/log/pods/(?P<namespace>[^_]+)_(?P<pod>[^_]+)_[^/]+/(?P<container>[^/]+)/.*\\\\.log$"
                  }
                  // PII & Secret Redaction
                  stage.replace {
                    expression = "(?i)(password|passwd|secret|token|api[_-]?key|authorization)\\\\s*[:=]\\\\s*([^\\\\s\\\\x22'&]+)"
                    replace = "***REDACTED***"
                  }
                  stage.replace {
                    expression = "(?i)Bearer\\\\s+[A-Za-z0-9\\\\-._~+/]+=*"
                    replace = "Bearer ***REDACTED***"
                  }
                  stage.labels {
                    values = {
                      namespace    = "namespace",
                      pod          = "pod",
                      container    = "container",
                      cluster_id   = "%s",
                      cluster_name = "%s",
                    }
                  }
                  stage.static_labels {
                    values = {
                      log_stream = "raw",
                    }
                  }
                  // Fan-out Raw vs. Audit/System Logs
                  stage.match {
                    selector = "{namespace=~\\"kube-system|a8s-system|argocd|cert-manager|cnpg-system|databases\\"}"
                    stage.static_labels {
                      values = {
                        log_stream = "audit",
                      }
                    }
                  }
                  stage.cri {}
                  forward_to = [loki.write.central_pipeline.receiver]
                }

                loki.write "central_pipeline" {
                  endpoint {
                    url = "%s"
                %s  }
                }

                // OTLP Receiver for Microservices & Monoliths -> Central OTel Gateway (Kafka -> Tempo/Jaeger)
                otelcol.receiver.otlp "default" {
                  grpc {
                    endpoint = "0.0.0.0:4317"
                  }
                  http {
                    endpoint = "0.0.0.0:4318"
                  }
                  output {
                    traces = [otelcol.processor.tail_sampling.default.input]
                  }
                }

                // Tail-Based Trace Sampling: keep all errors/slow traces (>500ms) + 25 percent of normal traces
                otelcol.processor.tail_sampling "default" {
                  decision_wait = "5s"
                  policy {
                    name = "errors-policy"
                    type = "status_code"
                    status_code { status_codes = ["ERROR"] }
                  }
                  policy {
                    name = "slow-traces-policy"
                    type = "latency"
                    latency { threshold_ms = 500 }
                  }
                  policy {
                    name = "probabilistic-policy"
                    type = "probabilistic"
                    probabilistic { sampling_percentage = 25 }
                  }
                  output {
                    traces = [otelcol.processor.batch.default.input]
                  }
                }

                otelcol.processor.batch "default" {
                  output {
                    traces = [otelcol.exporter.otlphttp.central_kafka.input]
                  }
                }

                otelcol.exporter.otlphttp "central_kafka" {
                  client {
                    endpoint = "%s"
                %s  }
                }

                // Node Exporter scraped by local Prometheus + Thanos Sidecar (uploaded to S3 thanos-metrics)
                prometheus.exporter.unix "node_metrics" {
                  procfs_path = "/host/proc"
                  sysfs_path  = "/host/sys"
                }
                %s%s""",
                cluster.getName(), cluster.getId(),
                cluster.getId(), cluster.getName(),
                telemetryProperties.getCentralLokiEndpoint(),
                cfHeadersBlock,
                telemetryProperties.getCentralOtlpEndpoint(),
                cfHeadersBlock,
                telemetryProperties.isEnableContinuousProfiling()
                        && telemetryProperties.getCentralPyroscopeEndpoint() != null
                        && !telemetryProperties.getCentralPyroscopeEndpoint().isBlank()
                        ? String.format("""

                // Continuous CPU Profiling via eBPF -> Central Pyroscope (Real-Time)
                discovery.kubernetes "ebpf_pods" {
                  role = "pod"
                  selectors {
                    role  = "pod"
                    field = "spec.nodeName=" + env("NODE_NAME")
                  }
                }

                discovery.relabel "ebpf_pods" {
                  targets = discovery.kubernetes.ebpf_pods.targets
                  // Only customers' apps. The system tools were nine tenths of the data, and nobody can see them in A8S
                  rule {
                    source_labels = ["__meta_kubernetes_namespace"]
                    regex         = "ws-.+"
                    action        = "keep"
                  }
                  rule {
                    source_labels = ["__meta_kubernetes_pod_phase"]
                    regex         = "Running"
                    action        = "keep"
                  }
                  rule {
                    source_labels = ["__meta_kubernetes_namespace", "__meta_kubernetes_pod_container_name"]
                    separator     = "/"
                    target_label  = "service_name"
                  }
                  rule {
                    source_labels = ["__meta_kubernetes_namespace"]
                    target_label  = "namespace"
                  }
                  rule {
                    source_labels = ["__meta_kubernetes_pod_name"]
                    target_label  = "pod"
                  }
                  rule {
                    target_label = "cluster_id"
                    replacement  = "%s"
                  }
                  rule {
                    target_label = "cluster_name"
                    replacement  = "%s"
                  }
                }

                pyroscope.ebpf "ebpf_profiles" {
                  targets    = discovery.relabel.ebpf_pods.output
                  forward_to = [pyroscope.write.central_pyroscope.receiver]
                }

                pyroscope.write "central_pyroscope" {
                  endpoint {
                    url = "%s"
                %s  }
                }
                """,
                cluster.getId(), cluster.getName(),
                telemetryProperties.getCentralPyroscopeEndpoint(),
                cfHeadersBlock)
                        : "",
                remoteWriteBlock
        );

        ConfigMap alloyConfig = new ConfigMapBuilder()
                .withNewMetadata()
                .withName("alloy-config")
                .withNamespace("a8s-system")
                .addToLabels("app.kubernetes.io/name", "alloy")
                .endMetadata()
                .withData(Map.of("config.alloy", alloyRiverConfig))
                .build();
        client.configMaps().inNamespace("a8s-system").resource(alloyConfig).serverSideApply();

        // 4. RBAC & Grafana Alloy DaemonSet with host proc/sys mounts, hostPID, eBPF profiling, and OTLP ports
        ServiceAccount alloySa = new ServiceAccountBuilder()
                .withNewMetadata().withName("alloy-shipper").withNamespace("a8s-system").endMetadata()
                .build();
        client.serviceAccounts().inNamespace("a8s-system").resource(alloySa).serverSideApply();

        ClusterRole alloyCr = new ClusterRoleBuilder()
                .withNewMetadata().withName("a8s-alloy-shipper").endMetadata()
                .addNewRule()
                .addToApiGroups("")
                .addToResources("pods", "nodes", "namespaces")
                .addToVerbs("get", "list", "watch")
                .endRule()
                .build();
        client.rbac().clusterRoles().resource(alloyCr).serverSideApply();

        ClusterRoleBinding alloyCrb = new ClusterRoleBindingBuilder()
                .withNewMetadata().withName("a8s-alloy-shipper").endMetadata()
                .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("a8s-alloy-shipper").endRoleRef()
                .addNewSubject().withKind("ServiceAccount").withName("alloy-shipper").withNamespace("a8s-system").endSubject()
                .build();
        client.rbac().clusterRoleBindings().resource(alloyCrb).serverSideApply();

        Map<String, String> alloyLabels = Map.of(
                "app.kubernetes.io/name", "alloy",
                "app.kubernetes.io/part-of", "a8s-platform"
        );

        String alloyChecksum = sha256Hex(alloyRiverConfig);
        DaemonSet alloyDaemonSet = new DaemonSetBuilder()
                .withNewMetadata()
                .withName("alloy-shipper")
                .withNamespace("a8s-system")
                .withLabels(alloyLabels)
                .endMetadata()
                .withNewSpec()
                .withNewSelector()
                .withMatchLabels(alloyLabels)
                .endSelector()
                .withNewTemplate()
                .withNewMetadata()
                .withLabels(alloyLabels)
                .addToAnnotations("platform.devops/config-checksum", alloyChecksum)
                .endMetadata()
                .withNewSpec()
                .withServiceAccountName("alloy-shipper")
                .withHostPID(true)
                .addNewContainer()
                .withName("alloy")
                .withImage("grafana/alloy:v1.0.0")
                .withArgs("run", "/etc/alloy/config.alloy", "--storage.path=/var/lib/alloy/data", "--server.http.listen-addr=0.0.0.0:12345", "--stability.level=public-preview")
                .addNewEnv()
                .withName("NODE_NAME")
                .withNewValueFrom().withNewFieldRef().withFieldPath("spec.nodeName").endFieldRef().endValueFrom()
                .endEnv()
                .withNewSecurityContext()
                .withPrivileged(telemetryProperties.isEnableContinuousProfiling())
                .endSecurityContext()
                .addNewPort().withName("http-metrics").withContainerPort(12345).endPort()
                .addNewPort().withName("otlp-grpc").withContainerPort(4317).endPort()
                .addNewPort().withName("otlp-http").withContainerPort(4318).endPort()
                .addNewVolumeMount()
                .withName("config")
                .withMountPath("/etc/alloy")
                .endVolumeMount()
                .addNewVolumeMount()
                .withName("varlog")
                .withMountPath("/var/log")
                .withReadOnly(true)
                .endVolumeMount()
                .addNewVolumeMount()
                .withName("varlibdockercontainers")
                .withMountPath("/var/lib/docker/containers")
                .withReadOnly(true)
                .endVolumeMount()
                .addNewVolumeMount()
                .withName("hostproc")
                .withMountPath("/host/proc")
                .withReadOnly(true)
                .endVolumeMount()
                .addNewVolumeMount()
                .withName("hostsys")
                .withMountPath("/host/sys")
                .withReadOnly(true)
                .endVolumeMount()
                .withNewResources()
                .addToRequests("cpu", new Quantity("100m"))
                .addToRequests("memory", new Quantity("128Mi"))
                .addToLimits("cpu", new Quantity("300m"))
                .addToLimits("memory", new Quantity("256Mi"))
                .endResources()
                .endContainer()
                .addNewVolume()
                .withName("config")
                .withNewConfigMap()
                .withName("alloy-config")
                .endConfigMap()
                .endVolume()
                .addNewVolume()
                .withName("varlog")
                .withNewHostPath()
                .withPath("/var/log")
                .endHostPath()
                .endVolume()
                .addNewVolume()
                .withName("varlibdockercontainers")
                .withNewHostPath()
                .withPath("/var/lib/docker/containers")
                .endHostPath()
                .endVolume()
                .addNewVolume()
                .withName("hostproc")
                .withNewHostPath()
                .withPath("/proc")
                .endHostPath()
                .endVolume()
                .addNewVolume()
                .withName("hostsys")
                .withNewHostPath()
                .withPath("/sys")
                .endHostPath()
                .endVolume()
                .endSpec()
                .endTemplate()
                .endSpec()
                .build();

        client.apps().daemonSets().inNamespace("a8s-system").resource(alloyDaemonSet).serverSideApply();

        // 5. ClusterIP Service for Alloy OTLP Receiver (4317/4318) & Node Metrics (12345)
        Service alloySvc = new ServiceBuilder()
                .withNewMetadata().withName("alloy-shipper").withNamespace("a8s-system").withLabels(alloyLabels).endMetadata()
                .withNewSpec()
                .withSelector(alloyLabels)
                .addNewPort().withName("http-metrics").withPort(12345).withTargetPort(new IntOrString(12345)).endPort()
                .addNewPort().withName("otlp-grpc").withPort(4317).withTargetPort(new IntOrString(4317)).endPort()
                .addNewPort().withName("otlp-http").withPort(4318).withTargetPort(new IntOrString(4318)).endPort()
                .endSpec()
                .build();
        client.services().inNamespace("a8s-system").resource(alloySvc).serverSideApply();
        log.info("Successfully deployed Alloy DaemonSet & Service in 'a8s-system' for cluster '{}'", cluster.getName());

        // 6. Deploy Prometheus + Thanos Sidecar (2h TSDB block uploads to S3 + gRPC :10901)
        deployPrometheusWithThanosSidecar(client, cluster);
    }

    /**
     * Deploys Prometheus StatefulSet with Thanos Sidecar in a8s-system.
     * Scrapes kube-state-metrics, Alloy node-exporter, cAdvisor, and app pods,
     * and uploads 2h TSDB blocks to MinIO/S3 via thanos-objectstore-config.
     */
    private void deployPrometheusWithThanosSidecar(KubernetesClient client, ClusterAggregate cluster) {
        log.info("Deploying Prometheus + Thanos Sidecar in 'a8s-system' for cluster '{}'...", cluster.getName());
        try {
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("a8s-prometheus").withNamespace("a8s-system").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("a8s-system").resource(sa).serverSideApply();

            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("a8s-prometheus").endMetadata()
                    .addNewRule()
                    .addToApiGroups("")
                    .addToResources("nodes", "nodes/proxy", "nodes/metrics", "services", "endpoints", "pods", "namespaces")
                    .addToVerbs("get", "list", "watch")
                    .endRule()
                    .addNewRule()
                    .addToApiGroups("networking.k8s.io")
                    .addToResources("ingresses")
                    .addToVerbs("get", "list", "watch")
                    .endRule()
                    .addNewRule()
                    .addToNonResourceURLs("/metrics", "/metrics/cadvisor")
                    .addToVerbs("get")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("a8s-prometheus").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("a8s-prometheus").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("a8s-prometheus").withNamespace("a8s-system").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            String shortClusterId = cluster.getId().toString().replace("-", "").substring(0, 8);
            String uniqueClusterLabel = (cluster.getName() != null ? cluster.getName().toLowerCase().replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "") : "cluster")
                    + "-" + shortClusterId;
            String resolvedMetricsMode = (cluster.getSpokeMetricsMode() != null && !cluster.getSpokeMetricsMode().isBlank())
                    ? cluster.getSpokeMetricsMode().trim()
                    : telemetryProperties.getSpokeMetricsMode();
            boolean useRemoteWrite = "remote_write".equalsIgnoreCase(resolvedMetricsMode)
                    || (cluster.getSpokeMetricsMode() == null && telemetryProperties.isEnablePromRemoteWrite());

            String promRemoteWriteYaml = "";
            if (useRemoteWrite
                    && telemetryProperties.getCentralPromRemoteWriteUrl() != null
                    && !telemetryProperties.getCentralPromRemoteWriteUrl().isBlank()) {
                boolean hasBasic = telemetryProperties.getOtlpAuthUser() != null
                        && !telemetryProperties.getOtlpAuthUser().isBlank()
                        && telemetryProperties.getOtlpAuthPassword() != null
                        && !telemetryProperties.getOtlpAuthPassword().isBlank();
                String basicYaml = hasBasic
                        ? String.format("""
                            basic_auth:
                              username: "%s"
                              password: "%s"
                        """, telemetryProperties.getOtlpAuthUser().trim(), telemetryProperties.getOtlpAuthPassword().trim())
                        : "";
                promRemoteWriteYaml = String.format("""

                    remote_write:
                      - url: "%s"
                    %s    queue_config:
                          max_samples_per_send: 2000
                          batch_send_deadline: 15s
                    """, telemetryProperties.getCentralPromRemoteWriteUrl().trim(), basicYaml);
            }
            String promYml = String.format("""
                    global:
                      scrape_interval: 15s
                      evaluation_interval: 15s
                      external_labels:
                        cluster_id: "%s"
                        cluster_name: "%s"
                        cluster: "%s"
                    %s

                    scrape_configs:
                      - job_name: 'prometheus'
                        static_configs:
                          - targets: ['localhost:9090']

                      - job_name: 'kube-state-metrics'
                        static_configs:
                          - targets: ['kube-state-metrics.a8s-system.svc:8080']

                      - job_name: 'alloy-node-exporter'
                        metrics_path: /api/v0/component/prometheus.exporter.unix.node_metrics/metrics
                        static_configs:
                          - targets: ['alloy-shipper.a8s-system.svc:12345']

                      - job_name: 'kubernetes-nodes-cadvisor'
                        scheme: https
                        tls_config:
                          ca_file: /var/run/secrets/kubernetes.io/serviceaccount/ca.crt
                          insecure_skip_verify: true
                        bearer_token_file: /var/run/secrets/kubernetes.io/serviceaccount/token
                        kubernetes_sd_configs:
                          - role: node
                        relabel_configs:
                          - action: labelmap
                            regex: __meta_kubernetes_node_label_(.+)
                          - target_label: __address__
                            replacement: kubernetes.default.svc:443
                          - source_labels: [__meta_kubernetes_node_name]
                            regex: (.+)
                            target_label: __metrics_path__
                            replacement: /api/v1/nodes/${1}/proxy/metrics/cadvisor

                      - job_name: 'kubernetes-pods'
                        kubernetes_sd_configs:
                          - role: pod
                        relabel_configs:
                          - source_labels: [__meta_kubernetes_pod_annotation_prometheus_io_scrape]
                            action: keep
                            regex: true
                          - source_labels: [__meta_kubernetes_pod_annotation_prometheus_io_path]
                            action: replace
                            target_label: __metrics_path__
                            regex: (.+)
                          - source_labels: [__address__, __meta_kubernetes_pod_annotation_prometheus_io_port]
                            action: replace
                            regex: ([^:]+)(?::\\d+)?;(\\d+)
                            replacement: $1:$2
                            target_label: __address__
                          - action: labelmap
                            regex: __meta_kubernetes_pod_label_(.+)
                          - source_labels: [__meta_kubernetes_namespace]
                            target_label: namespace
                          - source_labels: [__meta_kubernetes_pod_name]
                            target_label: pod
                    """,
                    cluster.getId(), cluster.getName(), uniqueClusterLabel, promRemoteWriteYaml
            );

            ConfigMap promCfg = new ConfigMapBuilder()
                    .withNewMetadata().withName("prometheus-config").withNamespace("a8s-system").endMetadata()
                    .withData(Map.of("prometheus.yml", promYml))
                    .build();
            client.configMaps().inNamespace("a8s-system").resource(promCfg).serverSideApply();

            Map<String, String> promLabels = Map.of(
                    "app.kubernetes.io/name", "prometheus-server",
                    "app.kubernetes.io/part-of", "a8s-platform"
            );

            String promChecksum = sha256Hex(promYml);
            StatefulSet promSts = new StatefulSetBuilder()
                    .withNewMetadata().withName("prometheus-server").withNamespace("a8s-system").withLabels(promLabels).endMetadata()
                    .withNewSpec()
                    .withServiceName("prometheus-server")
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(promLabels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata()
                    .withLabels(promLabels)
                    .addToAnnotations("platform.devops/config-checksum", promChecksum)
                    .endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("a8s-prometheus")
                    .withNewSecurityContext().withFsGroup(65534L).endSecurityContext()
                    .addNewContainer()
                    .withName("prometheus")
                    .withImage("prom/prometheus:v2.51.2")
                    .withArgs(
                            "--config.file=/etc/prometheus/prometheus.yml",
                            "--storage.tsdb.path=/prometheus",
                            "--storage.tsdb.retention.time=6h",
                            "--storage.tsdb.min-block-duration=2h",
                            "--storage.tsdb.max-block-duration=2h",
                            "--web.enable-lifecycle"
                    )
                    .addNewPort().withName("http").withContainerPort(9090).endPort()
                    .addNewVolumeMount().withName("prometheus-config").withMountPath("/etc/prometheus").endVolumeMount()
                    .addNewVolumeMount().withName("prometheus-data").withMountPath("/prometheus").endVolumeMount()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("100m"))
                    .addToRequests("memory", new Quantity("256Mi"))
                    .addToLimits("cpu", new Quantity("500m"))
                    .addToLimits("memory", new Quantity("1Gi"))
                    .endResources()
                    .endContainer()
                    .addNewContainer()
                    .withName("thanos-sidecar")
                    .withImage("quay.io/thanos/thanos:v0.37.2")
                    .withArgs(
                            "sidecar",
                            "--tsdb.path=/prometheus",
                            "--prometheus.url=http://127.0.0.1:9090",
                            "--objstore.config-file=/etc/thanos/bucket.yml",
                            "--grpc-address=0.0.0.0:10901",
                            "--http-address=0.0.0.0:10902"
                    )
                    .addNewPort().withName("grpc").withContainerPort(10901).endPort()
                    .addNewPort().withName("http").withContainerPort(10902).endPort()
                    .addNewVolumeMount().withName("prometheus-data").withMountPath("/prometheus").endVolumeMount()
                    .addNewVolumeMount().withName("thanos-objstore").withMountPath("/etc/thanos").withReadOnly(true).endVolumeMount()
                    .withNewResources()
                    .addToRequests("cpu", new Quantity("50m"))
                    .addToRequests("memory", new Quantity("128Mi"))
                    .addToLimits("cpu", new Quantity("250m"))
                    .addToLimits("memory", new Quantity("512Mi"))
                    .endResources()
                    .endContainer()
                    .addNewVolume()
                    .withName("prometheus-config")
                    .withNewConfigMap().withName("prometheus-config").endConfigMap()
                    .endVolume()
                    .addNewVolume()
                    .withName("prometheus-data")
                    .withNewEmptyDir().endEmptyDir()
                    .endVolume()
                    .addNewVolume()
                    .withName("thanos-objstore")
                    .withNewSecret().withSecretName("thanos-objectstore-config").endSecret()
                    .endVolume()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().statefulSets().inNamespace("a8s-system").resource(promSts).serverSideApply();

            Service promSvc = new ServiceBuilder()
                    .withNewMetadata().withName("prometheus-server").withNamespace("a8s-system").withLabels(promLabels).endMetadata()
                    .withNewSpec()
                    .withSelector(promLabels)
                    .addNewPort().withName("http").withPort(9090).withTargetPort(new IntOrString(9090)).endPort()
                    .addNewPort().withName("grpc").withPort(10901).withTargetPort(new IntOrString(10901)).endPort()
                    .addNewPort().withName("thanos-http").withPort(10902).withTargetPort(new IntOrString(10902)).endPort()
                    .endSpec()
                    .build();
            client.services().inNamespace("a8s-system").resource(promSvc).serverSideApply();

            if ("thanos_sidecar".equalsIgnoreCase(resolvedMetricsMode)) {
                Service thanosGrpcSvc = new ServiceBuilder()
                        .withNewMetadata().withName("prometheus-thanos-grpc").withNamespace("a8s-system").withLabels(promLabels).endMetadata()
                        .withNewSpec()
                        .withType("NodePort")
                        .withSelector(promLabels)
                        .addNewPort()
                        .withName("grpc")
                        .withPort(telemetryProperties.getThanosGrpcPort())
                        .withTargetPort(new IntOrString(10901))
                        .withNodePort(30901)
                        .endPort()
                        .endSpec()
                        .build();
                client.services().inNamespace("a8s-system").resource(thanosGrpcSvc).serverSideApply();
                log.info("Exposed 'a8s-system/prometheus-thanos-grpc' on NodePort 30901 for Central Thanos Querier on cluster '{}'", cluster.getName());
            } else {
                // Close the port again when the cluster was switched to sending its metrics out
                client.services().inNamespace("a8s-system").withName("prometheus-thanos-grpc").delete();
            }

            log.info("Successfully deployed Prometheus + Thanos Sidecar in 'a8s-system' for cluster '{}'", cluster.getName());
        } catch (Exception ex) {
            log.warn("Failed deploying Prometheus + Thanos Sidecar: {}", ex.getMessage());
        }
    }

    /**
     * Deploys kube-state-metrics into a8s-system for cluster-wide workload state monitoring.
     */
    private void ensureKubeStateMetrics(KubernetesClient client) {
        log.info("Ensuring kube-state-metrics is running in 'a8s-system'...");
        try {
            // ServiceAccount
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata().withName("kube-state-metrics").withNamespace("a8s-system").endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("a8s-system").resource(sa).serverSideApply();

            // ClusterRole
            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata().withName("kube-state-metrics").endMetadata()
                    .addNewRule()
                    .addToApiGroups("", "apps", "batch", "networking.k8s.io")
                    .addToResources("pods", "nodes", "services", "endpoints", "namespaces", "persistentvolumeclaims", "deployments", "statefulsets", "daemonsets")
                    .addToVerbs("get", "list", "watch")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).serverSideApply();

            // ClusterRoleBinding
            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata().withName("kube-state-metrics").endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io").withKind("ClusterRole").withName("kube-state-metrics").endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName("kube-state-metrics").withNamespace("a8s-system").endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).serverSideApply();

            // Deployment
            Map<String, String> labels = Map.of("app.kubernetes.io/name", "kube-state-metrics", "app.kubernetes.io/part-of", "a8s-platform");
            Deployment dep = new DeploymentBuilder()
                    .withNewMetadata().withName("kube-state-metrics").withNamespace("a8s-system").withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    .withNewTemplate()
                    .withNewMetadata().withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withServiceAccountName("kube-state-metrics")
                    .addNewContainer()
                    .withName("kube-state-metrics")
                    .withImage("registry.k8s.io/kube-state-metrics/kube-state-metrics:v2.10.0")
                    .addNewPort().withName("http-metrics").withContainerPort(8080).endPort()
                    .endContainer()
                    .endSpec()
                    .endTemplate()
                    .endSpec()
                    .build();
            client.apps().deployments().inNamespace("a8s-system").resource(dep).serverSideApply();

            // Service
            Service svc = new ServiceBuilder()
                    .withNewMetadata().withName("kube-state-metrics").withNamespace("a8s-system").withLabels(labels).endMetadata()
                    .withNewSpec()
                    .withSelector(labels)
                    .addNewPort().withName("http-metrics").withPort(8080).withNewTargetPort(8080).endPort()
                    .endSpec()
                    .build();
            client.services().inNamespace("a8s-system").resource(svc).serverSideApply();

            log.info("Successfully provisioned kube-state-metrics into 'a8s-system'");
        } catch (Exception ex) {
            log.warn("Failed provisioning kube-state-metrics: {}", ex.getMessage());
        }
    }

    private void inspectStorage(KubernetesClient client, List<ComponentInspectionResult> results) {
        try {
            List<StorageClass> scList = client.storage().v1().storageClasses().list().getItems();
            if (scList == null || scList.isEmpty()) {
                results.add(new ComponentInspectionResult("StorageClass", ComponentState.MISSING, "None", "Default StorageClass", "No StorageClass found. Default local-path CSI will be installed."));
            } else {
                StorageClass defaultSc = scList.stream().filter(sc -> {
                    Map<String, String> ann = sc.getMetadata() != null ? sc.getMetadata().getAnnotations() : null;
                    return ann != null && ("true".equalsIgnoreCase(ann.get("storageclass.kubernetes.io/is-default-class")) ||
                            "true".equalsIgnoreCase(ann.get("storageclass.beta.kubernetes.io/is-default-class")));
                }).findFirst().orElse(null);

                if (defaultSc != null) {
                    results.add(new ComponentInspectionResult("StorageClass", ComponentState.COMPATIBLE, defaultSc.getMetadata().getName(), "Default dynamic CSI", "Compatible default StorageClass found. Skipping install."));
                } else {
                    results.add(new ComponentInspectionResult("StorageClass", ComponentState.MISSING, scList.get(0).getMetadata().getName(), "Default StorageClass", "StorageClass exists but none marked default. Default provisioner will be configured."));
                }
            }
        } catch (Exception e) {
            results.add(new ComponentInspectionResult("StorageClass", ComponentState.CONFLICT, "Error", "Standard CSI", "Failed querying StorageClasses: " + e.getMessage()));
        }
    }

    private void inspectIngress(KubernetesClient client, List<ComponentInspectionResult> results) {
        try {
            var ingressClasses = client.network().v1().ingressClasses().list().getItems();
            if (ingressClasses == null || ingressClasses.isEmpty()) {
                results.add(new ComponentInspectionResult("IngressController", ComponentState.MISSING, "None", "networking.k8s.io/v1 IngressClass", "No IngressClass found. Standard Ingress will be configured."));
            } else {
                String name = ingressClasses.get(0).getMetadata().getName();
                results.add(new ComponentInspectionResult("IngressController", ComponentState.COMPATIBLE, name, "networking.k8s.io/v1", "Compatible IngressClass '" + name + "' found. Reusing existing ingress."));
            }
        } catch (Exception e) {
            results.add(new ComponentInspectionResult("IngressController", ComponentState.MISSING, "None", "Ingress v1", "Ingress check skipped, will provision standard controller."));
        }
    }

    private void inspectCertManager(KubernetesClient client, List<ComponentInspectionResult> results) {
        try {
            var crd = client.apiextensions().v1().customResourceDefinitions().withName("certificates.cert-manager.io").get();
            if (crd == null) {
                results.add(new ComponentInspectionResult("CertManager", ComponentState.MISSING, "None", "v1.15+", "Cert-Manager not found. Will configure TLS and webhooks."));
            } else {
                results.add(new ComponentInspectionResult("CertManager", ComponentState.COMPATIBLE, "v1", "v1", "Compatible Cert-Manager CRD found. Reusing existing."));
            }
        } catch (Exception e) {
            results.add(new ComponentInspectionResult("CertManager", ComponentState.MISSING, "None", "v1", "Cert-Manager check skipped."));
        }
    }

    private void inspectOperator(KubernetesClient client, String componentName, String crdName, String namespace, String deploymentName, String expectedVersion, List<ComponentInspectionResult> results) {
        try {
            var crd = client.apiextensions().v1().customResourceDefinitions().withName(crdName).get();
            var dep = client.apps().deployments().inNamespace(namespace).withName(deploymentName).get();
            if (crd == null || dep == null) {
                results.add(new ComponentInspectionResult(componentName, ComponentState.MISSING, "None", expectedVersion,
                        "Operator '" + componentName + "' (CRD: " + (crd != null) + ", Deployment: " + (dep != null) + ") is missing or incomplete. Safe to install."));
            } else {
                results.add(new ComponentInspectionResult(componentName, ComponentState.COMPATIBLE, expectedVersion, expectedVersion,
                        "Operator '" + componentName + "' is already present and compatible. Reusing."));
            }
        } catch (Exception e) {
            results.add(new ComponentInspectionResult(componentName, ComponentState.MISSING, "None", expectedVersion, "Safe to install: " + e.getMessage()));
        }
    }

    private void ensureNamespace(KubernetesClient client, String namespaceName) {
        if (client.namespaces().withName(namespaceName).get() == null) {
            client.namespaces().resource(new NamespaceBuilder().withNewMetadata().withName(namespaceName).endMetadata().build()).create();
            log.info("Created namespace '{}'", namespaceName);
        }
    }

    private KubernetesClient getClient(ClusterAggregate cluster) {
        // 1. Direct kubeconfig (Kubeconfig Import mode)
        String kubeconfig = cluster.getKubeconfigEncrypted();
        if (kubeconfig != null && !kubeconfig.isBlank()) {
            return new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(kubeconfig)).build();
        }

        // 2. Agent WebSocket proxy (BYOK / in-cluster agent mode — no port 6443 required)
        if (cluster.getId() != null && agentProxyPort.isAgentConnected(cluster.getId())) {
            log.info("Building agent-proxy KubernetesClient for cluster '{}' via WebSocket tunnel", cluster.getName());
            Config config = new ConfigBuilder(Config.empty())
                    .withMasterUrl("https://kubernetes.default.svc")
                    .withTrustCerts(true)
                    .withOauthToken("agent-proxy-" + cluster.getAgentToken())
                    .withHttp2Disable(true)
                    .build();
            // Override the HTTP client to route via agent WebSocket proxy
            return new KubernetesClientBuilder()
                    .withConfig(config)
                    .withHttpClientFactory(new AgentProxyHttpClientFactory(cluster.getId(), agentProxyPort))
                    .build();
        }

        // Never fall back to this machine's own Kubernetes connection: it may be a different cluster.
        throw new IllegalStateException("A8S has no connection to cluster '" + cluster.getName() + "': its agent is offline.");
    }

    /** A Quantity keeps its unit apart from its amount ("1930" and "m"), so the amount alone means nothing. */
    private static long parseCpuToMillis(Quantity quantity) {
        return quantity == null ? 0 : quantity.getNumericalAmount().movePointRight(3).longValue();
    }

    private static long parseMemToMiB(Quantity quantity) {
        return quantity == null ? 0 : quantity.getNumericalAmount().longValue() / (1024 * 1024);
    }

    @Override
    public LonghornPortForwardInfo startLonghornPortForward(ClusterAggregate cluster) {
        UUID clusterId = cluster.getId();
        LonghornPortForwardInfo existing = activeLonghornInfos.get(clusterId);
        if (existing != null && activeLonghornHandles.containsKey(clusterId)) {
            return existing;
        }

        String ingressDomain = cluster.getDefaultIngressDomain();
        String ingressUrl = (ingressDomain != null && !ingressDomain.isBlank())
                ? "http://longhorn." + ingressDomain
                : null;

        int localPort = findAvailablePort();
        String url = "http://localhost:" + localPort;
        String kubectlCmd = "kubectl -n longhorn-system port-forward svc/longhorn-frontend " + localPort + ":80";

        String kubeconfig = cluster.getKubeconfigEncrypted();
        if (kubeconfig != null && !kubeconfig.isBlank()) {
            KubernetesClient client = new KubernetesClientBuilder()
                    .withConfig(Config.fromKubeconfig(kubeconfig))
                    .build();
            try {
                LocalPortForward portForward = client.services()
                        .inNamespace("longhorn-system")
                        .withName("longhorn-frontend")
                        .portForward(80, localPort);
                AutoCloseable handle = () -> {
                    try { portForward.close(); } catch (Exception ignored) {}
                    try { client.close(); } catch (Exception ignored) {}
                };
                activeLonghornHandles.put(clusterId, handle);
                LonghornPortForwardInfo info = new LonghornPortForwardInfo(
                        clusterId, true, localPort, url, ingressUrl, kubectlCmd,
                        "Port-forward active for Longhorn UI (kubeconfig tunnel)."
                );
                activeLonghornInfos.put(clusterId, info);
                log.info("Started Longhorn port-forward for cluster '{}' at {}", cluster.getName(), url);
                return info;
            } catch (Exception ex) {
                try { client.close(); } catch (Exception ignored) {}
                throw new IllegalStateException("Failed to start Longhorn port-forward: " + ex.getMessage(), ex);
            }
        }

        if (clusterId != null && agentProxyPort.isAgentConnected(clusterId)) {
            try {
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", localPort), 0);
                server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
                server.createContext("/", exchange -> {
                    try {
                        String rawUri = exchange.getRequestURI().getRawPath();
                        String query = exchange.getRequestURI().getRawQuery();
                        String fullUri = (rawUri == null || rawUri.isEmpty() ? "/" : rawUri)
                                + (query != null ? "?" + query : "");
                        String k8sProxyPath = "/api/v1/namespaces/longhorn-system/services/http:longhorn-frontend:80/proxy" + fullUri;

                        // WebSocket upgrade paths cannot be proxied through the HTTP tunnel.
                        // Return a friendly 501 so the browser logs it rather than hanging.
                        String upgradeHeader = exchange.getRequestHeaders().getFirst("Upgrade");
                        if ("websocket".equalsIgnoreCase(upgradeHeader) || fullUri.contains("/v1/ws/")) {
                            byte[] msg = ("WebSocket not supported through agent tunnel. " +
                                    "Use: " + kubectlCmd).getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().set("Content-Type", "text/plain");
                            exchange.sendResponseHeaders(501, msg.length);
                            try (OutputStream os = exchange.getResponseBody()) { os.write(msg); }
                            return;
                        }

                        String reqBody = null;
                        try (InputStream is = exchange.getRequestBody()) {
                            byte[] bytes = is.readAllBytes();
                            if (bytes.length > 0) {
                                reqBody = new String(bytes, StandardCharsets.UTF_8);
                            }
                        }
                        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                        AgentProxyPort.K8sApiResponse resp = agentProxyPort.sendApiRequest(
                                clusterId, exchange.getRequestMethod(), k8sProxyPath, reqBody, contentType
                        );

                        byte[] respBytes = resp.body() != null
                                ? resp.body().getBytes(StandardCharsets.UTF_8)
                                : new byte[0];
                        exchange.getResponseHeaders().set("Content-Type", guessContentType(rawUri));
                        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                        exchange.sendResponseHeaders(resp.statusCode() > 0 ? resp.statusCode() : 200,
                                respBytes.length == 0 ? -1 : respBytes.length);
                        if (respBytes.length > 0) {
                            try (OutputStream os = exchange.getResponseBody()) {
                                os.write(respBytes);
                            }
                        }
                    } catch (Exception ex) {
                        byte[] err = ("Longhorn proxy error: " + ex.getMessage()).getBytes(StandardCharsets.UTF_8);
                        try {
                            exchange.sendResponseHeaders(502, err.length);
                            try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
                        } catch (Exception ignored) {}
                    } finally {
                        exchange.close();
                    }
                });
                server.start();
                AutoCloseable handle = () -> server.stop(0);
                activeLonghornHandles.put(clusterId, handle);
                LonghornPortForwardInfo info = new LonghornPortForwardInfo(
                        clusterId, true, localPort, url, ingressUrl, kubectlCmd,
                        "⚠️ Agent tunnel proxy started at " + url + " — static pages load but live Longhorn WebSocket streams require: " + kubectlCmd
                );
                activeLonghornInfos.put(clusterId, info);
                log.info("Started Longhorn agent HTTP proxy for cluster '{}' at {}", cluster.getName(), url);
                return info;
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to start Longhorn agent proxy: " + ex.getMessage(), ex);
            }
        }

        throw new IllegalStateException("Cluster is neither connected via kubeconfig nor via an active agent.");
    }

    @Override
    public void stopLonghornPortForward(UUID clusterId) {
        if (clusterId == null) return;
        activeLonghornInfos.remove(clusterId);
        AutoCloseable handle = activeLonghornHandles.remove(clusterId);
        if (handle != null) {
            try {
                handle.close();
                log.info("Stopped Longhorn port-forward for cluster {}", clusterId);
            } catch (Exception ignored) {}
        }
    }

    private record ArgoCdAddress(String scheme, int port) {
        String proxyPath() {
            return "/api/v1/namespaces/argocd/services/" + scheme + ":argocd-server:" + port + "/proxy";
        }

        String kubectlCommand(int localPort) {
            return "kubectl -n argocd port-forward svc/argocd-server " + localPort + ":" + port;
        }
    }

    /** A8S installs Argo CD with HTTPS, but an owner's own install often serves plain HTTP ("server.insecure"). */
    private static final List<ArgoCdAddress> ARGOCD_ADDRESSES = List.of(
            new ArgoCdAddress("https", 443), new ArgoCdAddress("http", 80), new ArgoCdAddress("http", 443));

    /** @param get reads a path through the Kubernetes API, or throws */
    private static ArgoCdAddress findArgoCdAddress(java.util.function.UnaryOperator<String> get) {
        List<String> failures = new ArrayList<>();
        for (ArgoCdAddress address : ARGOCD_ADDRESSES) {
            try {
                String answer = get.apply(address.proxyPath() + "/healthz");
                if (answer != null) return address;
                failures.add(address.scheme() + ":" + address.port() + " not found");
            } catch (Exception ex) {
                String reason = String.valueOf(ex.getMessage());
                failures.add(address.scheme() + ":" + address.port() + " " + (reason.length() > 160 ? reason.substring(0, 160) + "..." : reason));
            }
        }
        log.warn("Argo CD did not answer: {}", failures);
        throw new IllegalStateException("Argo CD on this cluster did not answer over HTTPS or HTTP. "
                + "Check that its argocd-server pod is running in the argocd namespace.");
    }

    @Override
    public ArgoCdPortForwardInfo startArgoCdPortForward(ClusterAggregate cluster) {
        UUID clusterId = cluster.getId();
        ArgoCdPortForwardInfo existing = activeArgoCdInfos.get(clusterId);
        if (existing != null && activeArgoCdHandles.containsKey(clusterId)) {
            return existing;
        }

        String adminPassword = readArgoCdInitialAdminPassword(cluster);
        int localPort = findAvailablePort();

        String kubeconfig = cluster.getKubeconfigEncrypted();
        if (kubeconfig != null && !kubeconfig.isBlank()) {
            KubernetesClient client = new KubernetesClientBuilder()
                    .withConfig(Config.fromKubeconfig(kubeconfig))
                    .build();
            try {
                ArgoCdAddress address = findArgoCdAddress(client::raw);
                String url = address.scheme() + "://localhost:" + localPort;
                String kubectlCmd = address.kubectlCommand(localPort);
                LocalPortForward portForward = client.services()
                        .inNamespace("argocd")
                        .withName("argocd-server")
                        .portForward(address.port(), localPort);
                AutoCloseable handle = () -> {
                    try { portForward.close(); } catch (Exception ignored) {}
                    try { client.close(); } catch (Exception ignored) {}
                };
                activeArgoCdHandles.put(clusterId, handle);
                ArgoCdPortForwardInfo info = new ArgoCdPortForwardInfo(
                        clusterId, true, localPort, url, "admin", adminPassword, kubectlCmd,
                        "Port-forward active for local Argo CD UI (kubeconfig tunnel)."
                );
                activeArgoCdInfos.put(clusterId, info);
                log.info("Started Argo CD port-forward for cluster '{}' at {}", cluster.getName(), url);
                return info;
            } catch (Exception ex) {
                try { client.close(); } catch (Exception ignored) {}
                throw new IllegalStateException("Failed to start Argo CD port-forward: " + ex.getMessage(), ex);
            }
        }

        if (clusterId != null && agentProxyPort.isAgentConnected(clusterId)) {
            String url = "http://localhost:" + localPort;
            try {
                ArgoCdAddress address = findArgoCdAddress(path -> {
                    AgentProxyPort.K8sApiResponse answer = agentProxyPort.sendApiRequest(clusterId, "GET", path, null, null);
                    if (answer.statusCode() != 200) {
                        throw new IllegalStateException(answer.statusCode() + " " + answer.body());
                    }
                    return answer.body();
                });
                String kubectlCmd = address.kubectlCommand(localPort);
                String proxyPrefix = address.proxyPath();
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", localPort), 0);
                server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
                server.createContext("/", exchange -> {
                    try {
                        String rawUri = exchange.getRequestURI().getRawPath();
                        String query = exchange.getRequestURI().getRawQuery();
                        String fullUri = (rawUri == null || rawUri.isEmpty() ? "/" : rawUri)
                                + (query != null ? "?" + query : "");
                        String k8sProxyPath = fullUri.startsWith(proxyPrefix) ? fullUri : (proxyPrefix + fullUri);

                        String reqBody = null;
                        try (InputStream is = exchange.getRequestBody()) {
                            byte[] bytes = is.readAllBytes();
                            if (bytes.length > 0) {
                                reqBody = new String(bytes, StandardCharsets.UTF_8);
                            }
                        }
                        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                        String cookieHeader = exchange.getRequestHeaders().getFirst("Cookie");
                        AgentProxyPort.K8sApiResponse resp = agentProxyPort.sendApiRequest(
                                clusterId, exchange.getRequestMethod(), k8sProxyPath, reqBody, contentType, cookieHeader
                        );

                        // SPA fallback: Argo CD returns 404 on browser refresh of client-side routes (/applications, /settings, /login)
                        // when Accept doesn't include text/html; serve root index.html so React Router handles the route.
                        if (resp.statusCode() == 404
                                && "GET".equalsIgnoreCase(exchange.getRequestMethod())
                                && rawUri != null
                                && !rawUri.startsWith("/api/")
                                && !rawUri.startsWith("/assets/")
                                && !rawUri.contains(".")) {
                            resp = agentProxyPort.sendApiRequest(
                                    clusterId, "GET", proxyPrefix + "/", null, null, cookieHeader
                            );
                        }

                        String upstreamCt = resp.contentType() != null && !resp.contentType().isBlank()
                                ? resp.contentType()
                                : null;
                        boolean isBinary = upstreamCt != null && (upstreamCt.startsWith("image/")
                                || upstreamCt.startsWith("font/")
                                || upstreamCt.contains("octet-stream")
                                || upstreamCt.contains("wasm"));

                        byte[] respBytes;
                        String resolvedContentType;
                        if (isBinary && resp.rawBody() != null && resp.rawBody().length > 0) {
                            respBytes = resp.rawBody();
                            resolvedContentType = upstreamCt;
                        } else {
                            String respBody = resp.body() != null ? resp.body() : "";
                            String trimmedLower = respBody.trim().toLowerCase(Locale.ROOT);
                            boolean isHtml = trimmedLower.startsWith("<!doctype html") || trimmedLower.startsWith("<html");
                            resolvedContentType = isHtml
                                    ? "text/html; charset=utf-8"
                                    : (upstreamCt != null
                                            ? upstreamCt
                                            : (rawUri != null && rawUri.startsWith("/api/")
                                                    ? "application/json; charset=utf-8"
                                                    : guessContentType(rawUri)));
                            if (isHtml || respBody.contains(proxyPrefix)) {
                                respBody = respBody.replace(proxyPrefix, "");
                            }
                            respBytes = respBody.getBytes(StandardCharsets.UTF_8);
                            if (rawUri != null && rawUri.startsWith("/api/v1/session") && resp.statusCode() == 200) {
                                int tokenIdx = respBody.indexOf("\"token\":\"");
                                if (tokenIdx >= 0) {
                                    int start = tokenIdx + 9;
                                    int end = respBody.indexOf('"', start);
                                    if (end > start) {
                                        String jwt = respBody.substring(start, end);
                                        exchange.getResponseHeaders().add("Set-Cookie", "argocd.token=" + jwt + "; Path=/; SameSite=Lax");
                                    }
                                }
                            }
                        }

                        exchange.getResponseHeaders().set("Content-Type", resolvedContentType);
                        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
                        int status = resp.statusCode() > 0 ? resp.statusCode() : 200;
                        if (respBytes.length == 0) {
                            exchange.sendResponseHeaders(status, -1);
                        } else {
                            exchange.sendResponseHeaders(status, respBytes.length);
                            try (OutputStream os = exchange.getResponseBody()) {
                                os.write(respBytes);
                            }
                        }
                    } catch (Exception ex) {
                        byte[] err = ("Argo CD proxy error: " + ex.getMessage()).getBytes(StandardCharsets.UTF_8);
                        try {
                            exchange.sendResponseHeaders(502, err.length);
                            try (OutputStream os = exchange.getResponseBody()) { os.write(err); }
                        } catch (Exception ignored) {}
                    } finally {
                        exchange.close();
                    }
                });
                server.start();
                AutoCloseable handle = () -> server.stop(0);
                activeArgoCdHandles.put(clusterId, handle);
                ArgoCdPortForwardInfo info = new ArgoCdPortForwardInfo(
                        clusterId, true, localPort, url, "admin", adminPassword, kubectlCmd,
                        "Local Argo CD UI proxy started at " + url + " (username: admin)."
                );
                activeArgoCdInfos.put(clusterId, info);
                log.info("Started Argo CD agent HTTP proxy for cluster '{}' at {}", cluster.getName(), url);
                return info;
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to start Argo CD agent proxy: " + ex.getMessage(), ex);
            }
        }

        throw new IllegalStateException("Cluster is neither connected via kubeconfig nor via an active agent.");
    }

    @Override
    public void stopArgoCdPortForward(UUID clusterId) {
        if (clusterId == null) return;
        activeArgoCdInfos.remove(clusterId);
        AutoCloseable handle = activeArgoCdHandles.remove(clusterId);
        if (handle != null) {
            try {
                handle.close();
                log.info("Stopped Argo CD port-forward for cluster {}", clusterId);
            } catch (Exception ignored) {}
        }
    }

    private String readArgoCdInitialAdminPassword(ClusterAggregate cluster) {
        try (KubernetesClient client = getClient(cluster)) {
            Secret secret = client.secrets().inNamespace("argocd")
                    .withName("argocd-initial-admin-secret")
                    .get();
            if (secret != null && secret.getData() != null && secret.getData().get("password") != null) {
                byte[] decoded = Base64.getDecoder().decode(secret.getData().get("password"));
                return new String(decoded, StandardCharsets.UTF_8).trim();
            }
        } catch (Exception ex) {
            log.warn("Could not read argocd-initial-admin-secret on cluster '{}': {}", cluster.getName(), ex.getMessage());
        }
        return null;
    }

    private void inspectArgoCd(KubernetesClient client, List<ComponentInspectionResult> results) {
        try {
            if (isArgoCdInstalled(client)) {
                results.add(new ComponentInspectionResult(
                        "ArgoCD",
                        ComponentState.COMPATIBLE,
                        argoCdProperties.getVersion(),
                        argoCdProperties.getVersion(),
                        "Argo CD already installed in namespace 'argocd'. Skipping install."
                ));
            } else {
                results.add(new ComponentInspectionResult(
                        "ArgoCD",
                        ComponentState.MISSING,
                        "None",
                        argoCdProperties.getVersion(),
                        "Argo CD not found. Will install into 'argocd' namespace (Kubespray argocd_enabled: true parity)."
                ));
            }
        } catch (Exception e) {
            results.add(new ComponentInspectionResult(
                    "ArgoCD",
                    ComponentState.MISSING,
                    "None",
                    argoCdProperties.getVersion(),
                    "Argo CD check skipped; will install if missing: " + e.getMessage()
            ));
        }
    }

    private boolean isArgoCdInstalled(KubernetesClient client) {
        try {
            var crd = client.apiextensions().v1().customResourceDefinitions()
                    .withName("applications.argoproj.io").get();
            if (crd == null) {
                return false;
            }
            var controllerSts = client.apps().statefulSets().inNamespace("argocd")
                    .withName("argocd-application-controller").get();
            var repoServerDep = client.apps().deployments().inNamespace("argocd")
                    .withName("argocd-repo-server").get();
            return controllerSts != null || repoServerDep != null;
        } catch (Exception ex) {
            log.debug("Argo CD existence check failed: {}", ex.getMessage());
            return false;
        }
    }

    /**
     * Stage 1: Idempotently installs Argo CD in namespace 'argocd' using the official upstream
     * manifest (same approach as Kubespray's argocd_enabled: true addon). Skips if already present.
     */
    private void inspectMetricsServer(KubernetesClient client, List<ComponentInspectionResult> results) {
        try {
            HasMetadata api = null;
            try {
                api = client.apiServices().withName("v1beta1.metrics.k8s.io").get();
            } catch (Exception ignored) {
            }
            Deployment dep = client.apps().deployments().inNamespace("kube-system").withName("metrics-server").get();
            if (isBrokenMetricsServerOfOurs(api, dep)) {
                results.add(new ComponentInspectionResult(
                        "MetricsServer",
                        ComponentState.MISSING,
                        "kube-system/metrics-server",
                        "Metrics Server",
                        "Metrics Server is installed but cannot read the servers. A8S will repair it."
                ));
            } else if (api != null || dep != null) {
                results.add(new ComponentInspectionResult(
                        "MetricsServer",
                        ComponentState.COMPATIBLE,
                        dep != null ? "kube-system/metrics-server" : "v1beta1.metrics.k8s.io",
                        "Kubernetes Metrics Server",
                        "Metrics Server already installed; reusing for live CPU/RAM metrics & HPA."
                ));
            } else {
                results.add(new ComponentInspectionResult(
                        "MetricsServer",
                        ComponentState.MISSING,
                        "Not Installed",
                        "Metrics Server",
                        "Will deploy Kubernetes Metrics Server into kube-system."
                ));
            }
        } catch (Exception ex) {
            log.warn("Could not inspect MetricsServer: {}", ex.getMessage());
            results.add(new ComponentInspectionResult(
                    "MetricsServer",
                    ComponentState.MISSING,
                    "Unknown",
                    "Metrics Server",
                    "Will attempt to deploy Kubernetes Metrics Server."
            ));
        }
    }

    /** Most clusters' servers have certificates without their IP, so Metrics Server cannot read them otherwise. */
    private static final String SKIP_SERVER_CERTIFICATES = "--kubelet-insecure-tls";
    String metricsServerManifest = "https://github.com/kubernetes-sigs/metrics-server/releases/latest/download/components.yaml";

    /** Only A8S's own copy: an owner may have good reasons for running theirs differently. */
    private static boolean isBrokenMetricsServerOfOurs(HasMetadata api, Deployment dep) {
        if (dep == null) {
            return api != null && ClusterToolCleaner.ownerOf(api) == ClusterToolCleaner.Owner.A8S;
        }
        if (ClusterToolCleaner.ownerOf(dep) != ClusterToolCleaner.Owner.A8S) return false;
        Container container = firstContainer(dep);
        return container == null || container.getArgs() == null || !container.getArgs().contains(SKIP_SERVER_CERTIFICATES);
    }

    private static Container firstContainer(Deployment dep) {
        var pod = dep.getSpec() != null && dep.getSpec().getTemplate() != null ? dep.getSpec().getTemplate().getSpec() : null;
        return pod == null || pod.getContainers() == null || pod.getContainers().isEmpty() ? null : pod.getContainers().get(0);
    }

    void ensureMetricsServer(KubernetesClient client) {
        log.info("Deploying Kubernetes Metrics Server into 'kube-system' from {}...", metricsServerManifest);
        try {
            List<HasMetadata> items;
            try (InputStream manifestStream = URI.create(metricsServerManifest).toURL().openStream()) {
                items = client.load(manifestStream).items();
            }
            // In the manifest itself: changing it afterwards collided with Kubernetes updating the same object.
            for (HasMetadata item : items) {
                Container container = item instanceof Deployment dep ? firstContainer(dep) : null;
                if (container == null) continue;
                List<String> args = container.getArgs() != null ? new ArrayList<>(container.getArgs()) : new ArrayList<>();
                if (!args.contains(SKIP_SERVER_CERTIFICATES)) args.add(SKIP_SERVER_CERTIFICATES);
                container.setArgs(args);
            }
            client.resourceList(items).forceConflicts().serverSideApply();
            log.info("Successfully deployed Kubernetes Metrics Server into 'kube-system'.");
        } catch (Exception ex) {
            log.warn("Failed to auto-install Kubernetes Metrics Server (non-fatal): {}", ex.getMessage());
        }
    }

    private void deployArgoCdIfMissing(KubernetesClient client, ClusterAggregate cluster) {
        if (isArgoCdInstalled(client)) {
            log.info("Argo CD is already installed in namespace 'argocd' on cluster '{}'. Skipping bootstrap install.", cluster.getName());
            return;
        }

        String version = (argoCdProperties.getVersion() != null && !argoCdProperties.getVersion().isBlank())
                ? argoCdProperties.getVersion().trim()
                : "v3.6.7";
        String manifestUrl = String.format(argoCdProperties.getManifestUrlTemplate(), version);
        log.info("Installing Argo CD {} into namespace 'argocd' on cluster '{}' from {} (Kubespray argocd_enabled: true parity)...",
                version, cluster.getName(), manifestUrl);

        try {
            if (client.namespaces().withName("argocd").get() == null) {
                Namespace argocdNs = new NamespaceBuilder()
                        .withNewMetadata()
                        .withName("argocd")
                        .addToLabels("a8s.istad.co/installed-argocd", "true")
                        .addToLabels("app.kubernetes.io/part-of", "a8s-platform")
                        .endMetadata()
                        .build();
                client.namespaces().resource(argocdNs).create();
                log.info("Created namespace 'argocd' on cluster '{}'.", cluster.getName());
            }

            try (InputStream manifestStream = URI.create(manifestUrl).toURL().openStream()) {
                client.load(manifestStream).inNamespace("argocd").forceConflicts().serverSideApply();
            }
            log.info("Argo CD {} installed successfully in namespace 'argocd' on cluster '{}'.", version, cluster.getName());
        } catch (Exception ex) {
            log.error("Failed to install Argo CD {} on cluster '{}': {}", version, cluster.getName(), ex.getMessage(), ex);
        }
    }

    /**
     * Stage 2: Deploys argocd-agent (spoke) into namespace 'argocd' so the private cluster
     * dials outbound over gRPC (:443) to the central Argo CD Principal hub.
     */
    @Override
    public ArgoCdAgentStatusInfo connectArgoCdAgent(ClusterAggregate cluster) {
        String principalAddr = argoCdProperties.getAgentPrincipalAddr();
        String agentMode = argoCdProperties.getAgentMode() != null ? argoCdProperties.getAgentMode() : "managed";

        try (KubernetesClient client = getClient(cluster)) {
            if (!isArgoCdInstalled(client)) {
                return new ArgoCdAgentStatusInfo(
                        cluster.getId(), false, false, false, "NOT_CONNECTED",
                        principalAddr, agentMode,
                        "Argo CD is not installed in namespace 'argocd' yet. Run Stage 1 cluster bootstrap first."
                );
            }

            String[] hostPort = splitHostPort(principalAddr, "443");
            String principalHost = hostPort[0];
            String principalPort = hostPort[1];

            // 1. ServiceAccount
            ServiceAccount sa = new ServiceAccountBuilder()
                    .withNewMetadata()
                    .withName("argocd-agent-agent")
                    .withNamespace("argocd")
                    .addToLabels("app.kubernetes.io/part-of", "argocd-agent")
                    .endMetadata()
                    .build();
            client.serviceAccounts().inNamespace("argocd").resource(sa).forceConflicts().serverSideApply();

            // 2. ClusterRole + ClusterRoleBinding
            ClusterRole cr = new ClusterRoleBuilder()
                    .withNewMetadata()
                    .withName("argocd-agent-agent")
                    .addToLabels("app.kubernetes.io/part-of", "argocd-agent")
                    .endMetadata()
                    .addNewRule()
                    .addToApiGroups("argoproj.io")
                    .addToResources("applications", "appprojects", "applicationsets")
                    .addToVerbs("get", "list", "watch", "create", "update", "patch", "delete")
                    .endRule()
                    .addNewRule()
                    .addToApiGroups("")
                    .addToResources("secrets", "configmaps", "namespaces", "events")
                    .addToVerbs("get", "list", "watch", "create", "update", "patch", "delete")
                    .endRule()
                    .build();
            client.rbac().clusterRoles().resource(cr).forceConflicts().serverSideApply();

            ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
                    .withNewMetadata()
                    .withName("argocd-agent-agent")
                    .addToLabels("app.kubernetes.io/part-of", "argocd-agent")
                    .endMetadata()
                    .withNewRoleRef()
                    .withApiGroup("rbac.authorization.k8s.io")
                    .withKind("ClusterRole")
                    .withName("argocd-agent-agent")
                    .endRoleRef()
                    .addNewSubject()
                    .withKind("ServiceAccount")
                    .withName("argocd-agent-agent")
                    .withNamespace("argocd")
                    .endSubject()
                    .build();
            client.rbac().clusterRoleBindings().resource(crb).forceConflicts().serverSideApply();

            // 3. Provision mTLS client certificate (from vm1 argocd/argocd-agent-ca) + hub namespace cluster-<uuid>
            String agentIdentity = "cluster-" + cluster.getId();
            String authMethod = argoCdProperties.getAgentAuthMethod() != null ? argoCdProperties.getAgentAuthMethod() : "mtls";
            if ("mtls".equalsIgnoreCase(authMethod)) {
                provisionHubNamespaceAndClientCert(client, agentIdentity);
            } else {
                String credsValue = argoCdProperties.getAgentAuthCredentials();
                if (credsValue == null || credsValue.isBlank()) {
                    credsValue = agentIdentity + ":" + (cluster.getAgentToken() != null ? cluster.getAgentToken() : cluster.getId());
                }
                Secret credsSecret = new SecretBuilder()
                        .withNewMetadata()
                        .withName("argocd-agent-credentials")
                        .withNamespace("argocd")
                        .addToLabels("app.kubernetes.io/part-of", "argocd-agent")
                        .endMetadata()
                        .withStringData(Map.of("credentials", credsValue))
                        .build();
                client.secrets().inNamespace("argocd").resource(credsSecret).forceConflicts().serverSideApply();
            }

            // The direct way, or the bridge when this cluster cannot reach Argo CD or Harbor
            ClusterBridge bridge = clusterBridge(principalHost, principalPort);
            String bridgeIp = bridge.isNeeded(client, ClusterBridge.choice(cluster.getBridgeMode())) ? bridge.install(client) : null;

            // 4. argocd-agent Deployment (spoke dialing outbound to central principal)
            List<String> args = new ArrayList<>();
            args.add("agent");
            args.add("--server-address=" + principalHost);
            args.add("--server-port=" + principalPort);
            args.add("--agent-mode=" + agentMode);
            args.add("--namespace=argocd");
            if ("mtls".equalsIgnoreCase(authMethod)) {
                args.add("--creds=mtls:any");
            } else {
                args.add("--creds=" + authMethod + ":/app/config/creds/credentials");
            }
            if (argoCdProperties.isAgentInsecureTls()) {
                args.add("--insecure-tls");
            }
            args.add("--healthz-port=" + AGENT_HEALTH_PORT);
            args.add("--log-level=info");

            Map<String, String> labels = Map.of(
                    "app.kubernetes.io/name", "argocd-agent",
                    "app.kubernetes.io/part-of", "argocd-agent"
            );

            var containerBuilder = new ContainerBuilder()
                    .withName("argocd-agent")
                    .withImage(argoCdProperties.getAgentImage())
                    .withArgs(args)
                    .addNewEnv().withName("ARGOCD_AGENT_CLUSTER_NAME").withValue(agentIdentity).endEnv()
                    // The agent answers this only while it is connected to the principal, so "ready" means connected.
                    .withNewReadinessProbe()
                    .withNewHttpGet().withPath("/healthz").withNewPort(AGENT_HEALTH_PORT).endHttpGet()
                    .withPeriodSeconds(5).withTimeoutSeconds(3).withFailureThreshold(3)
                    .endReadinessProbe();

            var podSpecBuilder = new PodSpecBuilder()
                    .withServiceAccountName("argocd-agent-agent");

            if (!"mtls".equalsIgnoreCase(authMethod)) {
                containerBuilder.addNewVolumeMount()
                        .withName("agent-creds")
                        .withMountPath("/app/config/creds")
                        .withReadOnly(true)
                        .endVolumeMount();
                podSpecBuilder.addNewVolume()
                        .withName("agent-creds")
                        .withNewSecret().withSecretName("argocd-agent-credentials").endSecret()
                        .endVolume();
            }

            podSpecBuilder.withContainers(containerBuilder.build());
            if (bridgeIp != null) {
                podSpecBuilder.addNewHostAlias().withIp(bridgeIp).withHostnames(principalHost).endHostAlias();
            }

            Deployment agentDep = new DeploymentBuilder()
                    .withNewMetadata()
                    .withName("argocd-agent")
                    .withNamespace("argocd")
                    .withLabels(labels)
                    .endMetadata()
                    .withNewSpec()
                    .withReplicas(1)
                    .withNewSelector().withMatchLabels(labels).endSelector()
                    // Never two agents at once: the principal knows this cluster by one identity
                    .withNewStrategy().withType("RollingUpdate").withNewRollingUpdate()
                    .withNewMaxSurge(0).withNewMaxUnavailable(1).endRollingUpdate().endStrategy()
                    .withNewTemplate()
                    .withNewMetadata()
                    .withLabels(labels)
                    .addToAnnotations(AGENT_RESTARTED_AT, java.time.Instant.now().toString())
                    .endMetadata()
                    .withSpec(podSpecBuilder.build())
                    .endTemplate()
                    .endSpec()
                    .build();

            client.apps().deployments().inNamespace("argocd").resource(agentDep).forceConflicts().serverSideApply();

            // 5. Allow argocd-agent to reach argocd-redis:6379 when CNI enforces NetworkPolicies (e.g., Calico on Kubespray)
            var agentRedisNetPol = new io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder()
                    .withNewMetadata()
                    .withName("argocd-agent-allow-redis")
                    .withNamespace("argocd")
                    .addToLabels("app.kubernetes.io/part-of", "argocd-agent")
                    .endMetadata()
                    .withNewSpec()
                    .withNewPodSelector()
                    .addToMatchLabels("app.kubernetes.io/name", "argocd-redis")
                    .endPodSelector()
                    .withPolicyTypes("Ingress")
                    .addNewIngress()
                    .addNewFrom()
                    .withNewPodSelector()
                    .addToMatchLabels("app.kubernetes.io/name", "argocd-agent")
                    .endPodSelector()
                    .endFrom()
                    .addNewPort()
                    .withProtocol("TCP")
                    .withNewPort(6379)
                    .endPort()
                    .endIngress()
                    .endSpec()
                    .build();
            client.network().v1().networkPolicies().inNamespace("argocd").resource(agentRedisNetPol).forceConflicts().serverSideApply();

            if (bridgeIp == null) {
                bridge.remove(client);
            }

            log.info("Deployed argocd-agent (id={}, auth={}, mode={}) in namespace 'argocd' on cluster '{}' targeting principal {}:{} {}",
                    agentIdentity, authMethod, agentMode, cluster.getName(), principalHost, principalPort,
                    bridgeIp != null ? "through the bridge" : "directly");

            // Wait until the agent has really reached the principal, or has had enough time to
            ArgoCdAgentStatusInfo statusInfo = getArgoCdAgentStatus(cluster);
            for (int i = 0; i < 50 && "CONNECTING".equals(statusInfo.status()); i++) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                statusInfo = getArgoCdAgentStatus(cluster);
            }
            return statusInfo;
        } catch (Exception ex) {
            log.error("Failed to deploy argocd-agent on cluster '{}': {}", cluster.getName(), ex.getMessage(), ex);
            return new ArgoCdAgentStatusInfo(
                    cluster.getId(), true, false, false, "FAILED",
                    principalAddr, agentMode,
                    "Failed to connect argocd-agent: " + ex.getMessage()
            );
        }
    }

    @Override
    public ArgoCdAgentStatusInfo getArgoCdAgentStatus(ClusterAggregate cluster) {
        String principalAddr = argoCdProperties.getAgentPrincipalAddr();
        String agentMode = argoCdProperties.getAgentMode() != null ? argoCdProperties.getAgentMode() : "managed";

        try (KubernetesClient client = getClient(cluster)) {
            boolean argocdInstalled = isArgoCdInstalled(client);
            Deployment dep = client.apps().deployments().inNamespace("argocd").withName("argocd-agent").get();
            if (dep == null) {
                return new ArgoCdAgentStatusInfo(
                        cluster.getId(), argocdInstalled, false, false, "NOT_CONNECTED",
                        principalAddr, agentMode,
                        argocdInstalled
                                ? "Argo CD is installed. Ready to connect to Central Argo CD Hub."
                                : "Argo CD is not installed yet.",
                        null, ClusterBridge.choice(cluster.getBridgeMode())
                );
            }
            boolean connected = isAgentConnected(client, dep);
            boolean bridged = !dep.getSpec().getTemplate().getSpec().getHostAliases().isEmpty();
            String status = connected ? "CONNECTED" : agentJustStarted(dep) ? "CONNECTING" : "FAILED";
            String msg = switch (status) {
                case "CONNECTED" -> bridged ? "Connected to Argo CD through the bridge." : "Connected to Argo CD directly.";
                case "CONNECTING" -> "Connecting to Argo CD...";
                default -> bridged
                        ? "Not connected. The bridge is installed, but Argo CD does not answer through it. Check that this cluster can open websites on port 443."
                        : "Not connected. This cluster cannot reach Argo CD directly. Choose Automatic or Always on to use the bridge.";
            };
            return new ArgoCdAgentStatusInfo(
                    cluster.getId(), argocdInstalled, true, connected, status,
                    principalAddr, agentMode, msg, bridged ? "BRIDGE" : "DIRECT", ClusterBridge.choice(cluster.getBridgeMode())
            );
        } catch (Exception ex) {
            log.warn("Failed checking argocd-agent status on cluster '{}': {}", cluster.getName(), ex.getMessage());
            return new ArgoCdAgentStatusInfo(
                    cluster.getId(), false, false, false, "NOT_CONNECTED",
                    principalAddr, agentMode,
                    "Unable to inspect cluster: " + ex.getMessage()
            );
        }
    }

    private ClusterBridge clusterBridge(String principalHost, String principalPort) {
        String harbor = registryUrl != null && !registryUrl.isBlank()
                ? registryUrl.trim().replaceFirst("^https?://", "").replaceAll("[/:].*$", "")
                : "harbor-production.seang.shop";
        return new ClusterBridge(
                new ClusterBridge.Addresses(principalHost, Integer.parseInt(principalPort), harbor, bridgeArgoCdHost, bridgeHarborHost),
                bridgeImage, bridgeHelperImage, java.time.Duration.ofSeconds(90), java.time.Duration.ofSeconds(2));
    }

    /** Running is not connected: the pod also runs while a firewall keeps it from Argo CD. */
    private boolean isAgentConnected(KubernetesClient client, Deployment dep) {
        var status = dep.getStatus();
        if (status == null || status.getReadyReplicas() == null || status.getReadyReplicas() < 1) return false;
        Long generation = dep.getMetadata().getGeneration();
        if (generation != null && !generation.equals(status.getObservedGeneration())) return false; // still about the old pod
        if (dep.getSpec().getTemplate().getSpec().getContainers().get(0).getReadinessProbe() != null) return true;
        // Installed by an older A8S, without the check. Ask the agent itself.
        return client.pods().inNamespace("argocd").withLabel("app.kubernetes.io/name", "argocd-agent").list().getItems().stream()
                .anyMatch(pod -> {
                    try {
                        return client.raw("/api/v1/namespaces/argocd/pods/" + pod.getMetadata().getName() + ":" + AGENT_HEALTH_PORT
                                + "/proxy/healthz") != null;
                    } catch (Exception ex) {
                        return false;
                    }
                });
    }

    private static boolean agentJustStarted(Deployment dep) {
        var annotations = dep.getSpec().getTemplate().getMetadata().getAnnotations();
        String startedAt = annotations != null ? annotations.get(AGENT_RESTARTED_AT) : null;
        try {
            return startedAt != null && java.time.Instant.parse(startedAt).isAfter(java.time.Instant.now().minusSeconds(90));
        } catch (java.time.format.DateTimeParseException ex) {
            return false;
        }
    }

    @Override
    public ArgoCdAgentStatusInfo disconnectArgoCdAgent(ClusterAggregate cluster) {
        String principalAddr = argoCdProperties.getAgentPrincipalAddr();
        String agentMode = argoCdProperties.getAgentMode() != null ? argoCdProperties.getAgentMode() : "managed";

        try (KubernetesClient client = getClient(cluster)) {
            removeArgoCdAgentResources(client);
            deleteHubNamespace(cluster);
            boolean argocdInstalled = isArgoCdInstalled(client);
            log.info("Disconnected argocd-agent from cluster '{}'.", cluster.getName());
            return new ArgoCdAgentStatusInfo(
                    cluster.getId(), argocdInstalled, false, false, "NOT_CONNECTED",
                    principalAddr, agentMode,
                    "argocd-agent disconnected from Central Argo CD Hub."
            );
        } catch (Exception ex) {
            log.warn("Failed disconnecting argocd-agent from cluster '{}': {}", cluster.getName(), ex.getMessage());
            return new ArgoCdAgentStatusInfo(
                    cluster.getId(), false, false, false, "FAILED",
                    principalAddr, agentMode,
                    "Disconnect failed: " + ex.getMessage()
            );
        }
    }

    private void removeArgoCdAgentResources(KubernetesClient client) {
        try { client.apps().deployments().inNamespace("argocd").withName("argocd-agent").delete(); } catch (Exception ignored) {}
        try { client.secrets().inNamespace("argocd").withName("argocd-agent-client-tls").delete(); } catch (Exception ignored) {}
        try { client.secrets().inNamespace("argocd").withName("argocd-agent-credentials").delete(); } catch (Exception ignored) {}
        try { client.serviceAccounts().inNamespace("argocd").withName("argocd-agent-agent").delete(); } catch (Exception ignored) {}
        try { client.rbac().clusterRoleBindings().withName("argocd-agent-agent").delete(); } catch (Exception ignored) {}
        try { client.rbac().clusterRoles().withName("argocd-agent-agent").delete(); } catch (Exception ignored) {}
    }

    /**
     * Connects to the central Argo CD hub cluster (via ARGOCD_HUB_KUBECONFIG_PATH in local dev,
     * or in-cluster ServiceAccount in production), reads argocd/argocd-agent-ca, creates the
     * matching cluster-<uuid> hub namespace, signs an mTLS client cert, and pushes
     * Secret/argocd-agent-client-tls into the spoke cluster.
     */
    private void provisionHubNamespaceAndClientCert(KubernetesClient spokeClient, String agentIdentity) throws Exception {
        try (KubernetesClient hubClient = buildHubKubernetesClient()) {
            Secret caSecret = hubClient.secrets().inNamespace("argocd").withName("argocd-agent-ca").get();
            if (caSecret == null || caSecret.getData() == null
                    || caSecret.getData().get("tls.crt") == null
                    || caSecret.getData().get("tls.key") == null) {
                throw new IllegalStateException("Central hub secret 'argocd/argocd-agent-ca' not found or missing tls.crt/tls.key.");
            }

            String caCertPem = new String(Base64.getDecoder().decode(caSecret.getData().get("tls.crt")), StandardCharsets.UTF_8);
            String caKeyPem = new String(Base64.getDecoder().decode(caSecret.getData().get("tls.key")), StandardCharsets.UTF_8);

            // Ensure matching cluster-<uuid> namespace exists on central hub
            if (hubClient.namespaces().withName(agentIdentity).get() == null) {
                Namespace hubNs = new NamespaceBuilder()
                        .withNewMetadata()
                        .withName(agentIdentity)
                        .addToLabels("app.kubernetes.io/part-of", "argocd-agent")
                        .addToLabels("a8s.istad.co/managed-by", "a8s-cluster")
                        .endMetadata()
                        .build();
                hubClient.namespaces().resource(hubNs).create();
                log.info("Created central hub namespace '{}' for argocd-agent spoke.", agentIdentity);
            }

            // Sign spoke client certificate with CN=cluster-<uuid>
            ArgoCdClientCertSigner.SignedClientCert signed = ArgoCdClientCertSigner.issueClientCert(
                    agentIdentity, caCertPem, caKeyPem
            );

            // Build mTLS cluster config JSON (argocd-agent-resource-proxy:9090 requires client cert mTLS)
            String certB64 = Base64.getEncoder().encodeToString(signed.certPem().getBytes(StandardCharsets.UTF_8));
            String keyB64 = Base64.getEncoder().encodeToString(signed.keyPem().getBytes(StandardCharsets.UTF_8));
            String caB64 = caSecret.getData().get("tls.crt");
            String clusterConfigJson = "{\"tlsClientConfig\":{\"insecure\":false,\"caData\":\""
                    + caB64 + "\",\"certData\":\"" + certB64 + "\",\"keyData\":\"" + keyB64 + "\"}}";

            // Ensure Argo CD cluster Secret exists in vm1's 'argocd' namespace so principal & Central UI map this agent
            Secret hubClusterSecret = new SecretBuilder()
                    .withNewMetadata()
                    .withName(agentIdentity)
                    .withNamespace("argocd")
                    .addToLabels("argocd.argoproj.io/secret-type", "cluster")
                    .addToLabels("argocd-agent.argoproj-labs.io/agent-name", agentIdentity)
                    .addToLabels("a8s.istad.co/managed-by", "a8s-cluster")
                    .endMetadata()
                    .withType("Opaque")
                    .withStringData(Map.of(
                            "name", agentIdentity,
                            "server", "https://argocd-agent-resource-proxy:9090?agentName=" + agentIdentity,
                            "config", clusterConfigJson
                    ))
                    .build();
            hubClient.secrets().inNamespace("argocd").resource(hubClusterSecret).forceConflicts().serverSideApply();
            log.info("Registered mTLS Argo CD cluster Secret 'argocd/{}' on central hub.", agentIdentity);

            // Push Secret/argocd-agent-client-tls into the private spoke cluster via a8s-agent
            Secret clientTlsSecret = new SecretBuilder()
                    .withNewMetadata()
                    .withName("argocd-agent-client-tls")
                    .withNamespace("argocd")
                    .addToLabels("app.kubernetes.io/part-of", "argocd-agent")
                    .endMetadata()
                    .withType("kubernetes.io/tls")
                    .withStringData(Map.of(
                            "tls.crt", signed.certPem(),
                            "tls.key", signed.keyPem()
                    ))
                    .build();
            spokeClient.secrets().inNamespace("argocd").resource(clientTlsSecret).forceConflicts().serverSideApply();
            log.info("Issued and applied mTLS Secret 'argocd/argocd-agent-client-tls' (CN={}) on spoke cluster.", agentIdentity);

            // Mirror Hub Argo CD repo-creds & repository Secrets into the spoke cluster's 'argocd' namespace
            // so spoke Argo CD can pull private GitOps repositories without manual SSH to client clusters.
            mirrorHubRepoCredsToSpoke(hubClient, spokeClient, agentIdentity);
        }
    }

    private void mirrorHubRepoCredsToSpoke(
            KubernetesClient hubClient,
            KubernetesClient spokeClient,
            String agentIdentity
    ) {
        try {
            ensureHubGitOpsRepoCreds(hubClient);
            int mirrored = 0;
            for (String secretType : List.of("repo-creds", "repository")) {
                var hubSecrets = hubClient.secrets()
                        .inNamespace("argocd")
                        .withLabel("argocd.argoproj.io/secret-type", secretType)
                        .list();
                if (hubSecrets == null || hubSecrets.getItems() == null) continue;
                for (Secret s : hubSecrets.getItems()) {
                    if (s == null || s.getMetadata() == null || s.getMetadata().getName() == null) continue;
                    Map<String, String> data = s.getData() != null ? new LinkedHashMap<>(s.getData()) : Map.of();
                    Secret copy = new SecretBuilder()
                            .withNewMetadata()
                            .withName(s.getMetadata().getName())
                            .withNamespace("argocd")
                            .addToLabels("argocd.argoproj.io/secret-type", secretType)
                            .addToLabels("a8s.istad.co/managed-by", "a8s-cluster")
                            .endMetadata()
                            .withType(s.getType() != null ? s.getType() : "Opaque")
                            .withData(data)
                            .build();
                    spokeClient.secrets().inNamespace("argocd").resource(copy).forceConflicts().serverSideApply();
                    mirrored++;
                }
            }
            // Ensure spoke Argo CD enables Kustomize Helm inflation (--enable-helm) for app-template stacks
            ConfigMap argocdCm = new ConfigMapBuilder()
                    .withNewMetadata()
                    .withName("argocd-cm")
                    .withNamespace("argocd")
                    .addToLabels("app.kubernetes.io/name", "argocd-cm")
                    .addToLabels("app.kubernetes.io/part-of", "argocd")
                    .endMetadata()
                    .addToData("kustomize.buildOptions", "--enable-helm --load-restrictor LoadRestrictionsNone")
                    .build();
            spokeClient.configMaps().inNamespace("argocd").resource(argocdCm).forceConflicts().serverSideApply();
            log.info("Ensured 'argocd/argocd-cm' has kustomize.buildOptions=--enable-helm --load-restrictor LoadRestrictionsNone on spoke '{}'.", agentIdentity);

            // Disable server-side diff so .status.* schema differences across Kubernetes versions never crash Argo CD comparison
            ConfigMap argocdCmdParamsCm = new ConfigMapBuilder()
                    .withNewMetadata()
                    .withName("argocd-cmd-params-cm")
                    .withNamespace("argocd")
                    .addToLabels("app.kubernetes.io/name", "argocd-cmd-params-cm")
                    .addToLabels("app.kubernetes.io/part-of", "argocd")
                    .endMetadata()
                    .addToData("controller.diff.server.side", "false")
                    .build();
            spokeClient.configMaps().inNamespace("argocd").resource(argocdCmdParamsCm).forceConflicts().serverSideApply();
            log.info("Ensured 'argocd/argocd-cmd-params-cm' has controller.diff.server.side=false on spoke '{}'.", agentIdentity);

            syncRegistryPullSecretToSpoke(spokeClient, agentIdentity);

            if (mirrored > 0) {
                log.info("Mirrored {} Argo CD GitOps credential Secret(s) from Hub to spoke '{}'.", mirrored, agentIdentity);
            }
        } catch (Exception ex) {
            log.warn("Could not mirror Hub repo-creds to spoke '{}': {}", agentIdentity, ex.getMessage());
        }
    }

    private KubernetesClient buildHubKubernetesClient() throws Exception {
        String hubPath = argoCdProperties.getHubKubeconfigPath();
        if (hubPath != null && !hubPath.isBlank()) {
            Path p = Path.of(hubPath.trim());
            if (!Files.exists(p)) {
                throw new IllegalStateException("ARGOCD_HUB_KUBECONFIG_PATH does not exist: " + p);
            }
            String kubeconfigYaml = Files.readString(p, StandardCharsets.UTF_8);
            return new KubernetesClientBuilder()
                    .withConfig(Config.fromKubeconfig(kubeconfigYaml))
                    .build();
        }
        // Production in-cluster ServiceAccount fallback (a8s-cluster running inside the central hub cluster)
        return new KubernetesClientBuilder().build();
    }

    /** @return false when the central Argo CD could not be reached or refused */
    private boolean deleteHubNamespace(ClusterAggregate cluster) {
        if (cluster == null || cluster.getId() == null) {
            return true;
        }
        String agentIdentity = "cluster-" + cluster.getId();
        try (KubernetesClient hubClient = buildHubKubernetesClient()) {
            try {
                if (hubClient.secrets().inNamespace("argocd").withName(agentIdentity).get() != null) {
                    hubClient.secrets().inNamespace("argocd").withName(agentIdentity).delete();
                    log.info("Deleted Argo CD cluster Secret 'argocd/{}' on central hub.", agentIdentity);
                }
            } catch (Exception ex) {
                log.warn("Could not delete Argo CD cluster Secret 'argocd/{}' on vm1: {}", agentIdentity, ex.getMessage());
            }
            Namespace hubNs = hubClient.namespaces().withName(agentIdentity).get();
            if (hubNs != null) {
                hubClient.namespaces().withName(agentIdentity).delete();
                log.info("Deleted central hub namespace '{}' on vm1 for cluster '{}'.", agentIdentity, cluster.getName());
            }
            return true;
        } catch (Exception ex) {
            log.warn("Could not delete central hub namespace '{}' on vm1: {}", agentIdentity, ex.getMessage());
            return false;
        }
    }

    private String[] splitHostPort(String address, String defaultPort) {
        if (address == null || address.isBlank()) {
            return new String[]{"argocd-principal.seang.shop", defaultPort};
        }
        String cleaned = address.trim().replaceFirst("^https?://", "").replaceAll("/.*$", "");
        int idx = cleaned.lastIndexOf(':');
        if (idx > 0 && idx < cleaned.length() - 1) {
            return new String[]{cleaned.substring(0, idx), cleaned.substring(idx + 1)};
        }
        return new String[]{cleaned, defaultPort};
    }

    private int findAvailablePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (Exception ex) {
            throw new IllegalStateException("Could not allocate local port for port-forward", ex);
        }
    }

    private String guessContentType(String path) {
        if (path == null || path.equals("/") || path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".json")) return "application/json; charset=utf-8";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".ico")) return "image/x-icon";
        if (path.endsWith(".woff2")) return "font/woff2";
        if (path.endsWith(".woff")) return "font/woff";
        return "application/octet-stream";
    }

    @Override
    public void installSecurityAddons(
            ClusterAggregate cluster,
            boolean includeFalco,
            String runtimeAlertWebhookUrl,
            java.util.function.Consumer<String> logConsumer
    ) {
        if (cluster == null || cluster.getId() == null) {
            throw new IllegalArgumentException("Cluster is required");
        }
        java.util.function.Consumer<String> emit = line -> {
            if (line == null || line.isBlank()) return;
            log.info("[security-addon:{}] {}", cluster.getName(), line);
            if (logConsumer != null) logConsumer.accept(line);
        };

        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        boolean agentOnline = agentProxyPort.isAgentConnected(cluster.getId());
        emit.accept("Target cluster: " + cluster.getName() + " (" + cluster.getId() + ")");
        emit.accept("Connection mode: " + (hasKubeconfig ? "Direct kubeconfig" : (agentOnline ? "A8S Agent gRPC Tunnel (CONNECTED)" : "OFFLINE")));

        if (!hasKubeconfig && !agentOnline) {
            String msg = "A8S Agent is offline for cluster '" + cluster.getName() + "' and no direct kubeconfig is stored.";
            emit.accept("ERROR: " + msg);
            throw new IllegalStateException(msg);
        }

        try {
            emit.accept("Verifying Helm CLI availability...");
            ensureHelmInstalled();
            emit.accept("Helm CLI ready. Opening Kubernetes API tunnel...");

            emit.accept("Adding Helm repository: kyverno (https://kyverno.github.io/kyverno/)");
            runHelmCommandStreaming(List.of("helm", "repo", "add", "kyverno", "https://kyverno.github.io/kyverno/"), List.of(), emit);
            if (includeFalco) {
                emit.accept("Adding Helm repository: falcosecurity (https://falcosecurity.github.io/charts)");
                runHelmCommandStreaming(List.of("helm", "repo", "add", "falcosecurity", "https://falcosecurity.github.io/charts"), List.of(), emit);
            }
            emit.accept("Updating Helm chart repositories...");
            runHelmCommandStreaming(List.of("helm", "repo", "update"), List.of(), emit);

            try (KubernetesClient client = getClient(cluster)) {
                toolCleaner.recordBeforeAddon(client, "kyverno");
                if (includeFalco) toolCleaner.recordBeforeAddon(client, "falco");
            } catch (Exception ex) {
                log.warn("Could not record the add-ons already on cluster '{}': {}", cluster.getName(), ex.getMessage());
            }

            if (hasKubeconfig) {
                try (HelmKubeconfigContext helmCtx = prepareHelmKubeconfig(cluster, "a8s-security-")) {
                    emit.accept("Installing Policy Engine (Kyverno v3.3.7) with Prometheus metrics into namespace 'kyverno'...");
                    runHelmCommandStreaming(
                            List.of("helm", "upgrade", "--install", "kyverno", "kyverno/kyverno",
                                    "--namespace", "kyverno",
                                    "--create-namespace",
                                    "--version", "3.3.7",
                                    "--set", "admissionController.replicas=1",
                                    "--set", "backgroundController.replicas=1",
                                    "--set", "cleanupController.replicas=1",
                                    "--set", "reportsController.replicas=1",
                                    "--set", "admissionController.metricsService.create=true",
                                    "--set", "backgroundController.metricsService.create=true",
                                    "--set", "reportsController.metricsService.create=true",
                                    "--wait",
                                    "--timeout", "6m"),
                            helmCtx.kubeconfigArgs(),
                            emit
                    );
                    emit.accept("Policy Engine (Kyverno) installed and healthy.");

                    // Apply starter Pod Security ClusterPolicies in Audit mode (non-breaking)
                    applyStarterKyvernoPolicies(cluster, emit);

                    if (includeFalco) {
                        emit.accept("Installing Runtime Guard (Falco + Falcosidekick, modern_ebpf + Prometheus metrics) into namespace 'falco'...");
                        List<String> falcoCmd = new ArrayList<>(List.of(
                                "helm", "upgrade", "--install", "falco", "falcosecurity/falco",
                                "--namespace", "falco",
                                "--create-namespace",
                                "--set", "driver.kind=modern_ebpf",
                                "--set", "tty=true",
                                "--set", "metrics.enabled=true",
                                "--set", "falcosidekick.enabled=true",
                                "--set", "falcosidekick.webui.enabled=true",
                                "--set", "falcosidekick.config.prometheus.enabled=true",
                                "--wait",
                                "--timeout", "6m"
                        ));
                        if (runtimeAlertWebhookUrl != null && !runtimeAlertWebhookUrl.isBlank()) {
                            emit.accept("Configuring Runtime Guard alert webhook -> " + runtimeAlertWebhookUrl.trim());
                            falcoCmd.add("--set");
                            falcoCmd.add("falcosidekick.config.webhook.address=" + runtimeAlertWebhookUrl.trim());
                        }
                        runHelmCommandStreaming(falcoCmd, helmCtx.kubeconfigArgs(), emit);
                        emit.accept("Runtime Guard (Falco + Falcosidekick) installed and healthy.");
                    }
                }
            } else {
                // Agent tunnel mode: render Helm charts locally and apply via JSON Fabric8 KubernetesClient
                // (avoids Helm's binary Protobuf Secret wire format over the JSON Agent tunnel)
                try (KubernetesClient client = getClient(cluster)) {
                    emit.accept("Rendering Policy Engine (Kyverno v3.3.7) manifests with Prometheus metrics...");
                    String kyvernoYaml = runHelmTemplateCapture(
                            List.of("helm", "template", "kyverno", "kyverno/kyverno",
                                    "--namespace", "kyverno",
                                    "--include-crds",
                                    "--version", "3.3.7",
                                    "--set", "admissionController.replicas=1",
                                    "--set", "backgroundController.replicas=1",
                                    "--set", "cleanupController.replicas=1",
                                    "--set", "reportsController.replicas=1",
                                    "--set", "admissionController.metricsService.create=true",
                                    "--set", "backgroundController.metricsService.create=true",
                                    "--set", "reportsController.metricsService.create=true"),
                            emit
                    );
                    applyRenderedHelmManifests(client, kyvernoYaml, "kyverno", emit);
                    emit.accept("Policy Engine (Kyverno) manifests applied via A8S Agent tunnel.");

                    // Wait for kyverno-admission-controller webhook to be Ready before applying ClusterPolicies & Falco
                    waitForDeploymentReady(client, "kyverno", "kyverno-admission-controller", 75, emit);
                    applyStarterKyvernoPolicies(cluster, emit);

                    if (includeFalco) {
                        emit.accept("Rendering Runtime Guard (Falco + Falcosidekick, modern_ebpf + Prometheus metrics) manifests...");
                        List<String> falcoTplCmd = new ArrayList<>(List.of(
                                "helm", "template", "falco", "falcosecurity/falco",
                                "--namespace", "falco",
                                "--include-crds",
                                "--set", "driver.kind=modern_ebpf",
                                "--set", "tty=true",
                                "--set", "metrics.enabled=true",
                                "--set", "falcosidekick.enabled=true",
                                "--set", "falcosidekick.webui.enabled=true",
                                "--set", "falcosidekick.config.prometheus.enabled=true"
                        ));
                        if (runtimeAlertWebhookUrl != null && !runtimeAlertWebhookUrl.isBlank()) {
                            emit.accept("Configuring Runtime Guard alert webhook -> " + runtimeAlertWebhookUrl.trim());
                            falcoTplCmd.add("--set");
                            falcoTplCmd.add("falcosidekick.config.webhook.address=" + runtimeAlertWebhookUrl.trim());
                        }
                        String falcoYaml = runHelmTemplateCapture(falcoTplCmd, emit);
                        applyRenderedHelmManifests(client, falcoYaml, "falco", emit);
                        emit.accept("Runtime Guard (Falco + Falcosidekick) manifests applied via A8S Agent tunnel.");
                    }
                }
            }
            emit.accept("SUCCESS: Security add-on dispatch completed on cluster '" + cluster.getName() + "'.");
        } catch (Exception ex) {
            emit.accept("ERROR: " + ex.getMessage());
            throw new IllegalStateException("Security add-on install failed on cluster '" + cluster.getName() + "': " + ex.getMessage(), ex);
        }
    }

    private String runHelmTemplateCapture(List<String> cmd, java.util.function.Consumer<String> emit) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        Process process = pb.start();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        Thread errReader = Thread.startVirtualThread(() -> {
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    stderr.append(line).append('\n');
                }
            } catch (Exception ignored) {}
        });
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                stdout.append(line).append('\n');
            }
        }
        int exitCode = process.waitFor();
        try { errReader.join(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        if (exitCode != 0) {
            throw new IllegalStateException("helm template exited with code " + exitCode + ": " + stderr.toString().trim());
        }
        if (emit != null && !stderr.isEmpty()) {
            for (String w : stderr.toString().split("\n")) {
                if (!w.isBlank()) emit.accept(w.trim());
            }
        }
        return stdout.toString();
    }

    private void waitForNamespaceNotTerminating(
            KubernetesClient client,
            String namespaceName,
            int maxWaitSeconds,
            java.util.function.Consumer<String> emit
    ) {
        long deadline = System.currentTimeMillis() + (maxWaitSeconds * 1000L);
        boolean announced = false;
        while (System.currentTimeMillis() < deadline) {
            try {
                Namespace ns = client.namespaces().withName(namespaceName).get();
                if (ns == null || ns.getMetadata() == null || ns.getMetadata().getDeletionTimestamp() == null) {
                    return;
                }
                if (!announced) {
                    emit.accept("Namespace '" + namespaceName + "' is finishing cleanup (Terminating) — waiting up to " + maxWaitSeconds + "s...");
                    announced = true;
                }
            } catch (Exception ignored) {
                return;
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        emit.accept("WARN: Namespace '" + namespaceName + "' is still terminating after " + maxWaitSeconds + "s.");
    }

    private void waitForDeploymentReady(
            KubernetesClient client,
            String namespaceName,
            String deploymentName,
            int maxWaitSeconds,
            java.util.function.Consumer<String> emit
    ) {
        emit.accept("Waiting for " + namespaceName + "/" + deploymentName + " to become Ready...");
        long deadline = System.currentTimeMillis() + (maxWaitSeconds * 1000L);
        while (System.currentTimeMillis() < deadline) {
            try {
                Deployment dep = client.apps().deployments().inNamespace(namespaceName).withName(deploymentName).get();
                if (dep != null && dep.getStatus() != null
                        && dep.getStatus().getReadyReplicas() != null
                        && dep.getStatus().getReadyReplicas() >= 1) {
                    emit.accept(namespaceName + "/" + deploymentName + " is Ready (1/1).");
                    // Brief pause so kube-proxy/Service endpoints propagate
                    try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    return;
                }
            } catch (Exception ignored) {
                // Keep polling
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        emit.accept("WARN: Timed out waiting for " + namespaceName + "/" + deploymentName + " readiness; continuing...");
    }

    private void applyRenderedHelmManifests(
            KubernetesClient client,
            String renderedYaml,
            String targetNamespace,
            java.util.function.Consumer<String> emit
    ) {
        waitForNamespaceNotTerminating(client, targetNamespace, 60, emit);
        ensureNamespace(client, targetNamespace);
        emit.accept("Ensured namespace '" + targetNamespace + "'. Parsing rendered Kubernetes manifests...");

        Set<String> clusterScopedKinds = Set.of(
                "Namespace", "ClusterRole", "ClusterRoleBinding", "CustomResourceDefinition",
                "PriorityClass", "ValidatingWebhookConfiguration", "MutatingWebhookConfiguration",
                "ClusterPolicy", "StorageClass", "IngressClass", "RuntimeClass", "APIService"
        );

        List<io.fabric8.kubernetes.api.model.HasMetadata> crds = new ArrayList<>();
        List<io.fabric8.kubernetes.api.model.HasMetadata> workloads = new ArrayList<>();

        String[] docs = renderedYaml.split("(?m)^---\\s*$");
        for (String rawDoc : docs) {
            String trimmed = rawDoc.trim();
            if (trimmed.isEmpty()) continue;
            // Skip pure-comment YAML chunks
            boolean hasYamlKey = false;
            for (String l : trimmed.split("\n")) {
                String lt = l.trim();
                if (!lt.isEmpty() && !lt.startsWith("#")) {
                    hasYamlKey = true;
                    break;
                }
            }
            if (!hasYamlKey) continue;

            try (java.io.ByteArrayInputStream is = new java.io.ByteArrayInputStream(trimmed.getBytes(StandardCharsets.UTF_8))) {
                List<io.fabric8.kubernetes.api.model.HasMetadata> items = client.load(is).items();
                if (items == null) continue;
                for (var item : items) {
                    if (item == null || item.getKind() == null) continue;
                    // Skip Helm lifecycle hook Jobs (pre-delete, post-delete, pre-upgrade, test, etc.)
                    if (item.getMetadata() != null && item.getMetadata().getAnnotations() != null) {
                        String hook = item.getMetadata().getAnnotations().get("helm.sh/hook");
                        if (hook != null && !hook.isBlank()) {
                            continue;
                        }
                    }
                    if (!clusterScopedKinds.contains(item.getKind())
                            && item.getMetadata() != null
                            && (item.getMetadata().getNamespace() == null || item.getMetadata().getNamespace().isBlank())) {
                        item.getMetadata().setNamespace(targetNamespace);
                    }
                    if ("CustomResourceDefinition".equals(item.getKind())) {
                        crds.add(item);
                    } else {
                        workloads.add(item);
                    }
                }
            } catch (Exception parseEx) {
                log.debug("Skipping non-standard YAML document in {}: {}", targetNamespace, parseEx.getMessage());
            }
        }

        if (!crds.isEmpty()) {
            emit.accept("Applying " + crds.size() + " CustomResourceDefinition(s) for '" + targetNamespace + "'...");
            int crdOk = 0;
            for (var crd : crds) {
                try {
                    client.resource(crd).forceConflicts().serverSideApply();
                    crdOk++;
                } catch (Exception ex) {
                    emit.accept("WARN: CRD " + (crd.getMetadata() != null ? crd.getMetadata().getName() : "?") + " -> " + ex.getMessage());
                }
            }
            emit.accept("Applied " + crdOk + "/" + crds.size() + " CRD(s).");
        }

        emit.accept("Applying " + workloads.size() + " Kubernetes resource(s) into '" + targetNamespace + "'...");
        int applied = 0;
        int failed = 0;
        for (var item : workloads) {
            try {
                client.resource(item).forceConflicts().serverSideApply();
                applied++;
            } catch (Exception ex) {
                failed++;
                String rName = item.getKind() + "/" + (item.getMetadata() != null ? item.getMetadata().getName() : "?");
                emit.accept("WARN: " + rName + " -> " + ex.getMessage());
            }
        }
        emit.accept("Applied " + applied + "/" + workloads.size() + " resource(s) for '" + targetNamespace + "'"
                + (failed > 0 ? " (" + failed + " warning(s))" : "") + ".");
        if (applied == 0 && !workloads.isEmpty()) {
            throw new IllegalStateException("Failed to apply any resources for '" + targetNamespace + "' over Agent tunnel.");
        }
    }

    private void applyStarterKyvernoPolicies(ClusterAggregate cluster, java.util.function.Consumer<String> emit) {
        emit.accept("Applying starter Kubernetes Pod Security policies (Audit mode)...");
        List<String> policyYamls = List.of(
                """
                apiVersion: kyverno.io/v1
                kind: ClusterPolicy
                metadata:
                  name: a8s-disallow-privileged-containers
                  annotations:
                    policies.kyverno.io/title: Disallow Privileged Containers
                    policies.kyverno.io/category: Pod Security Standards (Baseline)
                    policies.kyverno.io/severity: high
                    policies.kyverno.io/description: Privileged mode disables container isolation. Disallowed by default in Audit mode.
                spec:
                  validationFailureAction: Audit
                  background: true
                  rules:
                    - name: check-privileged
                      match:
                        any:
                          - resources:
                              kinds:
                                - Pod
                      exclude:
                        any:
                          - resources:
                              namespaces:
                                - kube-system
                                - kyverno
                                - falco
                                - longhorn-system
                      validate:
                        message: "Privileged mode is disallowed (securityContext.privileged must not be true)."
                        pattern:
                          spec:
                            =(initContainers):
                              - =(securityContext):
                                  =(privileged): "false"
                            containers:
                              - =(securityContext):
                                  =(privileged): "false"
                """,
                """
                apiVersion: kyverno.io/v1
                kind: ClusterPolicy
                metadata:
                  name: a8s-require-resource-limits
                  annotations:
                    policies.kyverno.io/title: Require CPU and Memory Limits
                    policies.kyverno.io/category: Best Practices
                    policies.kyverno.io/severity: medium
                    policies.kyverno.io/description: Containers should define CPU and memory limits to prevent noisy-neighbor resource exhaustion.
                spec:
                  validationFailureAction: Audit
                  background: true
                  rules:
                    - name: validate-resources
                      match:
                        any:
                          - resources:
                              kinds:
                                - Pod
                      exclude:
                        any:
                          - resources:
                              namespaces:
                                - kube-system
                                - kyverno
                                - falco
                                - longhorn-system
                      validate:
                        message: "CPU and memory limits are required on all containers."
                        pattern:
                          spec:
                            containers:
                              - resources:
                                  limits:
                                    memory: "?*"
                                    cpu: "?*"
                """,
                """
                apiVersion: kyverno.io/v1
                kind: ClusterPolicy
                metadata:
                  name: a8s-disallow-host-namespaces
                  annotations:
                    policies.kyverno.io/title: Disallow Host Namespaces
                    policies.kyverno.io/category: Pod Security Standards (Baseline)
                    policies.kyverno.io/severity: high
                    policies.kyverno.io/description: Sharing host PID, IPC, or network namespaces breaks pod isolation.
                spec:
                  validationFailureAction: Audit
                  background: true
                  rules:
                    - name: host-namespaces
                      match:
                        any:
                          - resources:
                              kinds:
                                - Pod
                      exclude:
                        any:
                          - resources:
                              namespaces:
                                - kube-system
                                - kyverno
                                - falco
                                - longhorn-system
                      validate:
                        message: "Sharing the host namespaces (hostPID, hostIPC, hostNetwork) is disallowed."
                        pattern:
                          spec:
                            =(hostPID): "false"
                            =(hostIPC): "false"
                            =(hostNetwork): "false"
                """
        );

        try (KubernetesClient client = getClient(cluster)) {
            io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext ctx =
                    new io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext.Builder()
                            .withGroup("kyverno.io")
                            .withVersion("v1")
                            .withKind("ClusterPolicy")
                            .withPlural("clusterpolicies")
                            .withNamespaced(false)
                            .build();
            int applied = 0;
            for (String yaml : policyYamls) {
                try (java.io.ByteArrayInputStream is = new java.io.ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))) {
                    io.fabric8.kubernetes.api.model.GenericKubernetesResource resource =
                            client.genericKubernetesResources(ctx).load(is).item();
                    client.genericKubernetesResources(ctx).resource(resource).forceConflicts().serverSideApply();
                    applied++;
                    emit.accept("Applied ClusterPolicy: " + (resource.getMetadata() != null ? resource.getMetadata().getName() : "policy"));
                } catch (Exception pEx) {
                    emit.accept("WARN: Could not apply starter policy (" + pEx.getMessage() + ")");
                }
            }
            emit.accept("Starter Pod Security policies applied (" + applied + "/" + policyYamls.size() + ") in Audit mode.");
        } catch (Exception ex) {
            emit.accept("WARN: Starter policy application skipped: " + ex.getMessage());
        }
    }

    @Override
    public Map<String, Object> inspectSecurityAddonsHealth(ClusterAggregate cluster) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("clusterId", cluster != null && cluster.getId() != null ? cluster.getId().toString() : "");
        if (cluster == null || cluster.getId() == null) {
            result.put("agentConnected", false);
            return result;
        }

        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        boolean agentOnline = agentProxyPort.isAgentConnected(cluster.getId());
        result.put("agentConnected", hasKubeconfig || agentOnline);
        result.put("checkedAt", java.time.Instant.now().toString());

        if (!hasKubeconfig && !agentOnline) {
            result.put("policyEngine", Map.of("installed", false, "healthy", false, "ready", 0, "desired", 0, "status", "AGENT_OFFLINE"));
            result.put("runtimeGuard", Map.of("installed", false, "healthy", false, "ready", 0, "desired", 0, "status", "AGENT_OFFLINE"));
            return result;
        }

        try (KubernetesClient client = getClient(cluster)) {
            // Policy Engine (kyverno namespace deployments)
            int kyDesired = 0;
            int kyReady = 0;
            int kyDeployCount = 0;
            try {
                var kyDeps = client.apps().deployments().inNamespace("kyverno").list();
                if (kyDeps != null && kyDeps.getItems() != null) {
                    for (Deployment d : kyDeps.getItems()) {
                        kyDeployCount++;
                        int desired = d.getSpec() != null && d.getSpec().getReplicas() != null ? d.getSpec().getReplicas() : 1;
                        int ready = d.getStatus() != null && d.getStatus().getReadyReplicas() != null ? d.getStatus().getReadyReplicas() : 0;
                        kyDesired += desired;
                        kyReady += ready;
                    }
                }
            } catch (Exception ignored) {
                // Namespace may not exist yet
            }
            boolean kyInstalled = kyDeployCount > 0;
            boolean kyHealthy = kyInstalled && kyDesired > 0 && kyReady >= kyDesired;
            String kyStatus = !kyInstalled ? "NOT_INSTALLED" : (kyHealthy ? "HEALTHY" : "DEGRADED");
            result.put("policyEngine", Map.of(
                    "installed", kyInstalled,
                    "healthy", kyHealthy,
                    "ready", kyReady,
                    "desired", kyDesired,
                    "status", kyStatus
            ));

            // Runtime Guard (falco namespace DaemonSet + Falcosidekick Deployment)
            int faDesired = 0;
            int faReady = 0;
            int faWorkloads = 0;
            try {
                var faDsList = client.apps().daemonSets().inNamespace("falco").list();
                if (faDsList != null && faDsList.getItems() != null) {
                    for (DaemonSet ds : faDsList.getItems()) {
                        faWorkloads++;
                        int desired = ds.getStatus() != null && ds.getStatus().getDesiredNumberScheduled() != null
                                ? ds.getStatus().getDesiredNumberScheduled() : 0;
                        int ready = ds.getStatus() != null && ds.getStatus().getNumberReady() != null
                                ? ds.getStatus().getNumberReady() : 0;
                        faDesired += desired;
                        faReady += ready;
                    }
                }
                var faDeps = client.apps().deployments().inNamespace("falco").list();
                if (faDeps != null && faDeps.getItems() != null) {
                    for (Deployment d : faDeps.getItems()) {
                        faWorkloads++;
                        int desired = d.getSpec() != null && d.getSpec().getReplicas() != null ? d.getSpec().getReplicas() : 1;
                        int ready = d.getStatus() != null && d.getStatus().getReadyReplicas() != null ? d.getStatus().getReadyReplicas() : 0;
                        faDesired += desired;
                        faReady += ready;
                    }
                }
            } catch (Exception ignored) {
                // Namespace may not exist yet
            }
            boolean faInstalled = faWorkloads > 0;
            boolean faHealthy = faInstalled && faDesired > 0 && faReady >= faDesired;
            String faStatus = !faInstalled ? "NOT_INSTALLED" : (faHealthy ? "HEALTHY" : "DEGRADED");
            result.put("runtimeGuard", Map.of(
                    "installed", faInstalled,
                    "healthy", faHealthy,
                    "ready", faReady,
                    "desired", faDesired,
                    "status", faStatus
            ));
        } catch (Exception ex) {
            log.warn("Failed inspecting security add-on health for cluster '{}': {}", cluster.getName(), ex.getMessage());
            result.put("policyEngine", Map.of("installed", false, "healthy", false, "ready", 0, "desired", 0, "status", "ERROR"));
            result.put("runtimeGuard", Map.of("installed", false, "healthy", false, "ready", 0, "desired", 0, "status", "ERROR"));
            result.put("error", ex.getMessage());
        }
        return result;
    }

    @Override
    public java.util.Set<String> publicAddresses(ClusterAggregate cluster) {
        java.util.Set<String> found = new java.util.LinkedHashSet<>();
        if (cluster == null || cluster.getId() == null) return found;
        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        if (hasKubeconfig || agentProxyPort.isAgentConnected(cluster.getId())) {
            try (KubernetesClient client = getClient(cluster)) {
                for (Service service : client.services().inAnyNamespace().list().getItems()) {
                    if (service.getSpec() == null) continue;
                    if (service.getStatus() != null && service.getStatus().getLoadBalancer() != null
                            && service.getStatus().getLoadBalancer().getIngress() != null) {
                        service.getStatus().getLoadBalancer().getIngress().forEach(way -> addPublicIpv4(found, way.getIp()));
                    }
                    if (service.getSpec().getExternalIPs() != null) {
                        service.getSpec().getExternalIPs().forEach(ip -> addPublicIpv4(found, ip));
                    }
                }
                java.util.Set<String> noted = new java.util.LinkedHashSet<>();
                for (Node node : client.nodes().list().getItems()) {
                    if (node.getStatus() != null && node.getStatus().getAddresses() != null) {
                        node.getStatus().getAddresses().forEach(address -> addPublicIpv4(found, address.getAddress()));
                    }
                    if (node.getMetadata().getAnnotations() != null) {
                        node.getMetadata().getAnnotations().forEach((key, value) -> {
                            if (key.toLowerCase(java.util.Locale.ROOT).endsWith("ip")) addPublicIpv4(noted, value);
                        });
                    }
                }
                found.addAll(noted);
            } catch (Exception ex) {
                log.debug("Could not read the addresses of cluster '{}': {}", cluster.getName(), ex.getMessage());
            }
        }
        addPublicIpv4(found, cluster.getMetricsHost()); // the owner typed this one, for central monitoring
        addPublicIpv4(found, cluster.getApiServerEndpoint());
        // Last: behind a router this is where the cluster goes out, often not where visitors come in
        addPublicIpv4(found, agentProxyPort.getAgentRemoteIp(cluster.getId()));
        return found;
    }

    private static void addPublicIpv4(java.util.Set<String> found, String text) {
        String ip = extractPublicIpv4FromText(text);
        if (ip != null) found.add(ip);
    }

    private static String extractPublicIpv4FromText(String text) {
        if (text == null || text.isBlank()) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b((?:\\d{1,3}\\.){3}\\d{1,3})\\b").matcher(text);
        while (m.find()) {
            String ip = m.group(1);
            if (isPublicIpv4(ip)) return ip;
        }
        return null;
    }

    private static boolean isPublicIpv4(String ip) {
        if (ip == null || ip.isBlank()) return false;
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            int c = Integer.parseInt(parts[2]);
            int d = Integer.parseInt(parts[3]);
            if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) return false;
            if (a == 10 || a == 127 || a == 0) return false;
            if (a == 172 && b >= 16 && b <= 31) return false;
            if (a == 192 && b == 168) return false;
            if (a == 169 && b == 254) return false;
            if (a == 100 && b >= 64 && b <= 127) return false;
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    @Override
    public void syncRegistryPullSecrets(ClusterAggregate cluster) {
        if (cluster == null || cluster.getId() == null) return;
        if (registryUsername == null || registryUsername.isBlank() || registryPassword == null || registryPassword.isBlank()) {
            return;
        }
        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        boolean agentOnline = agentProxyPort.isAgentConnected(cluster.getId());
        if (!hasKubeconfig && !agentOnline) return;

        try (KubernetesClient client = getClient(cluster)) {
            String label = cluster.getName() != null ? cluster.getName() : cluster.getId().toString();
            syncRegistryPullSecretToSpoke(client, label);
        } catch (Exception ex) {
            log.debug("Failed to sync registry pull secret on cluster '{}': {}", cluster.getName(), ex.getMessage());
        }
    }

    private void syncRegistryPullSecretToSpoke(KubernetesClient spokeClient, String clusterLabel) {
        if (registryUsername == null || registryUsername.isBlank() || registryPassword == null || registryPassword.isBlank()) {
            log.warn("Cluster '{}' gets no Harbor login, so new apps cannot download their images: "
                    + "HARBOR_PULL_USERNAME/HARBOR_PULL_PASSWORD are not set.", clusterLabel);
            return;
        }
        String server = (registryUrl != null && !registryUrl.isBlank())
                ? registryUrl.trim().replaceFirst("^https?://", "").replaceAll("/+$", "")
                : "harbor-production.seang.shop";
        String secretName = (registrySecretName != null && !registrySecretName.isBlank())
                ? registrySecretName.trim() : "registry-secret";

        try {
            String auth = Base64.getEncoder().encodeToString(
                    (registryUsername.trim() + ":" + registryPassword).getBytes(StandardCharsets.UTF_8));
            String dockerConfigJson = "{\"auths\":{\"" + server + "\":{\"username\":\""
                    + registryUsername.trim().replace("\\", "\\\\").replace("\"", "\\\"")
                    + "\",\"password\":\""
                    + registryPassword.replace("\\", "\\\\").replace("\"", "\\\"")
                    + "\",\"auth\":\"" + auth + "\"}}}";
            String encodedConfig = Base64.getEncoder().encodeToString(
                    dockerConfigJson.getBytes(StandardCharsets.UTF_8));

            // 1. Ensure template secret exists in a8s-system
            ensureNamespace(spokeClient, "a8s-system");
            Secret templateSecret = new SecretBuilder()
                    .withNewMetadata()
                    .withName(secretName)
                    .withNamespace("a8s-system")
                    .addToLabels("app.kubernetes.io/managed-by", "a8s-cluster")
                    .endMetadata()
                    .withType("kubernetes.io/dockerconfigjson")
                    .withData(Map.of(".dockerconfigjson", encodedConfig))
                    .build();
            spokeClient.secrets().inNamespace("a8s-system").resource(templateSecret).forceConflicts().serverSideApply();

            // 2. Sync into every active ws-* workspace namespace on the cluster
            int syncedNamespaces = 0;
            NamespaceList namespaces = spokeClient.namespaces().list();
            if (namespaces != null && namespaces.getItems() != null) {
                for (Namespace ns : namespaces.getItems()) {
                    String nsName = ns.getMetadata() != null ? ns.getMetadata().getName() : null;
                    if (nsName == null || !nsName.startsWith("ws-")) continue;
                    String phase = ns.getStatus() != null ? ns.getStatus().getPhase() : null;
                    if ("Terminating".equalsIgnoreCase(phase)) continue;

                    Secret wsSecret = new SecretBuilder()
                            .withNewMetadata()
                            .withName(secretName)
                            .withNamespace(nsName)
                            .addToLabels("app.kubernetes.io/managed-by", "a8s-cluster")
                            .endMetadata()
                            .withType("kubernetes.io/dockerconfigjson")
                            .withData(Map.of(".dockerconfigjson", encodedConfig))
                            .build();
                    spokeClient.secrets().inNamespace(nsName).resource(wsSecret).forceConflicts().serverSideApply();
                    syncedNamespaces++;
                }
            }

            // 3. If Kyverno is installed, ensure ClusterPolicy auto-clones registry-secret into all future ws-* namespaces
            try {
                boolean hasKyvernoCrd = spokeClient.apiextensions().v1().customResourceDefinitions()
                        .withName("clusterpolicies.kyverno.io").get() != null;
                if (hasKyvernoCrd) {
                    String policyYaml = "apiVersion: kyverno.io/v1\n"
                            + "kind: ClusterPolicy\n"
                            + "metadata:\n"
                            + "  name: a8s-sync-registry-secret\n"
                            + "  labels:\n"
                            + "    app.kubernetes.io/managed-by: a8s-cluster\n"
                            + "spec:\n"
                            + "  generateExisting: true\n"
                            + "  rules:\n"
                            + "    - name: sync-harbor-registry-secret\n"
                            + "      match:\n"
                            + "        any:\n"
                            + "          - resources:\n"
                            + "              kinds:\n"
                            + "                - Namespace\n"
                            + "              names:\n"
                            + "                - 'ws-*'\n"
                            + "      generate:\n"
                            + "        apiVersion: v1\n"
                            + "        kind: Secret\n"
                            + "        name: " + secretName + "\n"
                            + "        namespace: '{{request.object.metadata.name}}'\n"
                            + "        synchronize: true\n"
                            + "        clone:\n"
                            + "          namespace: a8s-system\n"
                            + "          name: " + secretName + "\n";
                    try (InputStream is = new java.io.ByteArrayInputStream(policyYaml.getBytes(StandardCharsets.UTF_8))) {
                        spokeClient.load(is).forceConflicts().serverSideApply();
                    }
                }
            } catch (Exception kyvEx) {
                log.debug("Skipping Kyverno registry-secret ClusterPolicy on '{}': {}", clusterLabel, kyvEx.getMessage());
            }

            // 4. If cert-manager is installed, heal cert-manager CRDs (Cluster scope + status subresource) and ensure ClusterIssuer
            try {
                var existingCiCrd = spokeClient.apiextensions().v1().customResourceDefinitions()
                        .withName("clusterissuers.cert-manager.io").get();
                if (existingCiCrd != null) {
                    // Heal wrong Namespaced scope on clusterissuers.cert-manager.io from older bootstrap
                    if (existingCiCrd.getSpec() != null && !"Cluster".equalsIgnoreCase(existingCiCrd.getSpec().getScope())) {
                        log.info("Healing clusterissuers.cert-manager.io scope from Namespaced -> Cluster on '{}'...", clusterLabel);
                        spokeClient.apiextensions().v1().customResourceDefinitions()
                                .withName("clusterissuers.cert-manager.io").delete();
                        ensureCrd(spokeClient, "clusterissuers.cert-manager.io", "cert-manager.io", "ClusterIssuer", "clusterissuers", "clusterissuer", "v1");
                    }
                    // Ensure status subresource exists on all cert-manager CRDs so cert-manager controller can update /status
                    for (String cmCrdName : List.of(
                            "certificates.cert-manager.io",
                            "certificaterequests.cert-manager.io",
                            "issuers.cert-manager.io",
                            "clusterissuers.cert-manager.io",
                            "orders.acme.cert-manager.io",
                            "challenges.acme.cert-manager.io")) {
                        try {
                            var cmCrd = spokeClient.apiextensions().v1().customResourceDefinitions().withName(cmCrdName).get();
                            if (cmCrd != null && cmCrd.getSpec() != null && cmCrd.getSpec().getVersions() != null) {
                                boolean missingStatus = cmCrd.getSpec().getVersions().stream()
                                        .anyMatch(v -> v.getSubresources() == null || v.getSubresources().getStatus() == null);
                                if (missingStatus) {
                                    spokeClient.apiextensions().v1().customResourceDefinitions()
                                            .withName(cmCrdName)
                                            .edit(c -> {
                                                for (var v : c.getSpec().getVersions()) {
                                                    if (v.getSubresources() == null) {
                                                        v.setSubresources(new io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceSubresourcesBuilder()
                                                                .withNewStatus().endStatus().build());
                                                    } else if (v.getSubresources().getStatus() == null) {
                                                        v.getSubresources().setStatus(new io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceSubresourceStatus());
                                                    }
                                                }
                                                return c;
                                            });
                                    log.info("Enabled status subresource on CRD '{}' on '{}'.", cmCrdName, clusterLabel);
                                }
                            }
                        } catch (Exception patchEx) {
                            log.debug("Could not patch status subresource on '{}': {}", cmCrdName, patchEx.getMessage());
                        }
                    }

                    String issuerName = (tlsClusterIssuerName != null && !tlsClusterIssuerName.isBlank())
                            ? tlsClusterIssuerName.trim() : "letsencrypt-prod";
                    String acmeEmail = (tlsAcmeEmail != null && !tlsAcmeEmail.isBlank())
                            ? tlsAcmeEmail.trim() : "pengseangsim210@gmail.com";
                    String acmeServer = (tlsAcmeServer != null && !tlsAcmeServer.isBlank())
                            ? tlsAcmeServer.trim() : "https://acme-v02.api.letsencrypt.org/directory";
                    String ingressClass = (tlsIngressClassName != null && !tlsIngressClassName.isBlank())
                            ? tlsIngressClassName.trim() : "traefik";

                    io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext issuerCtx =
                            new io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext.Builder()
                                    .withGroup("cert-manager.io")
                                    .withVersion("v1")
                                    .withKind("ClusterIssuer")
                                    .withPlural("clusterissuers")
                                    .withNamespaced(false)
                                    .build();

                    var existingIssuer = spokeClient.genericKubernetesResources(issuerCtx)
                            .withName(issuerName)
                            .get();
                    if (existingIssuer == null) {
                        String issuerJson = "{"
                                + "\"apiVersion\":\"cert-manager.io/v1\","
                                + "\"kind\":\"ClusterIssuer\","
                                + "\"metadata\":{\"name\":\"" + issuerName + "\",\"labels\":{\"app.kubernetes.io/managed-by\":\"a8s-cluster\"}},"
                                + "\"spec\":{\"acme\":{"
                                + "\"email\":\"" + acmeEmail + "\","
                                + "\"server\":\"" + acmeServer + "\","
                                + "\"privateKeySecretRef\":{\"name\":\"" + issuerName + "-account-key\"},"
                                + "\"solvers\":[{\"http01\":{\"ingress\":{\"ingressClassName\":\"" + ingressClass + "\"}}}]"
                                + "}}}";
                        spokeClient.genericKubernetesResources(issuerCtx)
                                .load(new java.io.ByteArrayInputStream(issuerJson.getBytes(StandardCharsets.UTF_8)))
                                .create();
                        log.info("Created cert-manager ClusterIssuer '{}' (email={}, ingressClass={}) on '{}'.",
                                issuerName, acmeEmail, ingressClass, clusterLabel);
                    }
                }
            } catch (Exception cmEx) {
                log.warn("Could not ensure cert-manager ClusterIssuer on '{}': {}", clusterLabel, cmEx.getMessage());
            }

            if (syncedNamespaces > 0) {
                log.info("Synced Harbor pull secret '{}' ({}) to a8s-system + {} workspace namespace(s) on '{}'.",
                        secretName, server, syncedNamespaces, clusterLabel);
            }
        } catch (Exception ex) {
            log.warn("Could not sync Harbor pull secret '{}' to spoke '{}': {}", secretName, clusterLabel, ex.getMessage());
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> fetchKyvernoPolicyReports(ClusterAggregate cluster) {
        if (cluster == null || cluster.getId() == null) return List.of();
        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        boolean agentOnline = agentProxyPort.isAgentConnected(cluster.getId());
        if (!hasKubeconfig && !agentOnline) return List.of();

        try (KubernetesClient client = getClient(cluster)) {
            io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext prCtx =
                    new io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext.Builder()
                            .withGroup("wgpolicyk8s.io")
                            .withVersion("v1alpha2")
                            .withKind("PolicyReport")
                            .withPlural("policyreports")
                            .withNamespaced(true)
                            .build();

            var list = client.genericKubernetesResources(prCtx).inAnyNamespace().list();
            if (list == null || list.getItems() == null || list.getItems().isEmpty()) {
                return List.of();
            }

            Map<String, Map<String, Object>> byNamespace = new LinkedHashMap<>();
            for (var item : list.getItems()) {
                String ns = item.getMetadata() != null && item.getMetadata().getNamespace() != null
                        ? item.getMetadata().getNamespace() : "default";
                if (ns.equals("kube-system") || ns.equals("kube-public") || ns.equals("kube-node-lease")
                        || ns.equals("kyverno") || ns.equals("falco")) {
                    continue;
                }

                Map<String, Object> agg = byNamespace.computeIfAbsent(ns, k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("namespace", k);
                    m.put("clusterName", cluster.getName() != null ? cluster.getName() : cluster.getId().toString());
                    m.put("enforcementMode", "Audit");
                    m.put("passCount", 0);
                    m.put("failCount", 0);
                    m.put("warnCount", 0);
                    m.put("errorCount", 0);
                    m.put("skipCount", 0);
                    m.put("policies", new ArrayList<Map<String, Object>>());
                    return m;
                });

                Map<String, Object> props = item.getAdditionalProperties();
                if (props != null && props.get("summary") instanceof Map<?, ?> summary) {
                    agg.put("passCount", ((Number) agg.get("passCount")).intValue() + toSafeInt(summary.get("pass")));
                    agg.put("failCount", ((Number) agg.get("failCount")).intValue() + toSafeInt(summary.get("fail")));
                    agg.put("warnCount", ((Number) agg.get("warnCount")).intValue() + toSafeInt(summary.get("warn")));
                    agg.put("errorCount", ((Number) agg.get("errorCount")).intValue() + toSafeInt(summary.get("error")));
                    agg.put("skipCount", ((Number) agg.get("skipCount")).intValue() + toSafeInt(summary.get("skip")));
                }

                if (props != null && props.get("results") instanceof List<?> results) {
                    List<Map<String, Object>> policies = (List<Map<String, Object>>) agg.get("policies");
                    for (Object rObj : results) {
                        if (!(rObj instanceof Map<?, ?> r) || policies.size() >= 30) continue;
                        String resultStatus = String.valueOf(r.get("result") != null ? r.get("result") : "pass");
                        if ("pass".equalsIgnoreCase(resultStatus) && policies.size() >= 10) continue;
                        Map<String, Object> pEntry = new LinkedHashMap<>();
                        pEntry.put("policy", String.valueOf(r.get("policy") != null ? r.get("policy") : "policy"));
                        pEntry.put("rule", String.valueOf(r.get("rule") != null ? r.get("rule") : ""));
                        pEntry.put("result", resultStatus);
                        pEntry.put("severity", String.valueOf(r.get("severity") != null ? r.get("severity") : "medium"));
                        pEntry.put("message", String.valueOf(r.get("message") != null ? r.get("message") : ""));
                        policies.add(pEntry);
                    }
                }
            }
            return new ArrayList<>(byNamespace.values());
        } catch (Exception ex) {
            log.debug("PolicyReport fetch skipped for cluster '{}': {}", cluster.getName(), ex.getMessage());
            return List.of();
        }
    }

    private int toSafeInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        try {
            return v == null ? 0 : Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception ignored) {
            return 0;
        }
    }

    @Override
    public void uninstallSecurityAddons(
            ClusterAggregate cluster,
            boolean removeKyverno,
            boolean removeFalco,
            java.util.function.Consumer<String> logConsumer
    ) {
        if (cluster == null || cluster.getId() == null) {
            throw new IllegalArgumentException("Cluster is required");
        }
        java.util.function.Consumer<String> emit = line -> {
            if (line == null || line.isBlank()) return;
            log.info("[security-addon-uninstall:{}] {}", cluster.getName(), line);
            if (logConsumer != null) logConsumer.accept(line);
        };

        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        boolean agentOnline = agentProxyPort.isAgentConnected(cluster.getId());
        emit.accept("Starting security add-on uninstall on cluster '" + cluster.getName() + "'...");
        if (!hasKubeconfig && !agentOnline) {
            String msg = "A8S Agent is offline for cluster '" + cluster.getName() + "' and no direct kubeconfig is stored.";
            emit.accept("ERROR: " + msg);
            throw new IllegalStateException(msg);
        }

        try {
            if (hasKubeconfig) {
                try (HelmKubeconfigContext helmCtx = prepareHelmKubeconfig(cluster, "a8s-security-uninstall-")) {
                    ensureHelmInstalled();
                    if (removeFalco) {
                        emit.accept("Uninstalling Runtime Guard (falco) from namespace 'falco'...");
                        runHelmCommandStreaming(
                                List.of("helm", "uninstall", "falco", "--namespace", "falco", "--ignore-not-found"),
                                helmCtx.kubeconfigArgs(),
                                emit
                        );
                    }
                    if (removeKyverno) {
                        emit.accept("Uninstalling Policy Engine (kyverno) from namespace 'kyverno'...");
                        runHelmCommandStreaming(
                                List.of("helm", "uninstall", "kyverno", "--namespace", "kyverno", "--ignore-not-found"),
                                helmCtx.kubeconfigArgs(),
                                emit
                        );
                    }
                }
            } else {
                // Agent tunnel mode: delete security add-on namespaces and cluster-scoped resources over JSON tunnel
                try (KubernetesClient client = getClient(cluster)) {
                    if (removeFalco) {
                        emit.accept("Removing Runtime Guard (namespace 'falco' & cluster RBAC) via A8S Agent tunnel...");
                        try { client.rbac().clusterRoleBindings().withLabel("app.kubernetes.io/instance", "falco").delete(); } catch (Exception ignored) {}
                        try { client.rbac().clusterRoles().withLabel("app.kubernetes.io/instance", "falco").delete(); } catch (Exception ignored) {}
                        try {
                            if (client.namespaces().withName("falco").get() != null) {
                                client.namespaces().withName("falco").delete();
                            }
                        } catch (Exception ignored) {}
                        emit.accept("Runtime Guard (falco) removed.");
                    }
                    if (removeKyverno) {
                        emit.accept("Removing Policy Engine (namespace 'kyverno', webhooks, policies & RBAC) via A8S Agent tunnel...");
                        try {
                            var vwcList = client.admissionRegistration().v1().validatingWebhookConfigurations().list();
                            if (vwcList != null && vwcList.getItems() != null) {
                                for (var vwc : vwcList.getItems()) {
                                    String name = vwc.getMetadata() != null ? vwc.getMetadata().getName() : "";
                                    if (name.startsWith("kyverno-")) {
                                        client.admissionRegistration().v1().validatingWebhookConfigurations().withName(name).delete();
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                        try {
                            var mwcList = client.admissionRegistration().v1().mutatingWebhookConfigurations().list();
                            if (mwcList != null && mwcList.getItems() != null) {
                                for (var mwc : mwcList.getItems()) {
                                    String name = mwc.getMetadata() != null ? mwc.getMetadata().getName() : "";
                                    if (name.startsWith("kyverno-")) {
                                        client.admissionRegistration().v1().mutatingWebhookConfigurations().withName(name).delete();
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                        try { client.rbac().clusterRoleBindings().withLabel("app.kubernetes.io/instance", "kyverno").delete(); } catch (Exception ignored) {}
                        try { client.rbac().clusterRoles().withLabel("app.kubernetes.io/instance", "kyverno").delete(); } catch (Exception ignored) {}
                        try {
                            if (client.namespaces().withName("kyverno").get() != null) {
                                client.namespaces().withName("kyverno").delete();
                            }
                        } catch (Exception ignored) {}
                        emit.accept("Policy Engine (kyverno) removed.");
                    }
                }
            }
            emit.accept("SUCCESS: Security add-ons uninstalled cleanly on cluster '" + cluster.getName() + "'.");
        } catch (Exception ex) {
            emit.accept("ERROR: " + ex.getMessage());
            throw new IllegalStateException("Security add-on uninstall failed on cluster '" + cluster.getName() + "': " + ex.getMessage(), ex);
        }
    }

    private void runHelmCommandStreaming(
            List<String> baseCmd,
            List<String> extraArgs,
            java.util.function.Consumer<String> emit
    ) throws Exception {
        List<String> fullCmd = new ArrayList<>(baseCmd);
        if (extraArgs != null) {
            fullCmd.addAll(extraArgs);
        }
        ProcessBuilder pb = new ProcessBuilder(fullCmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        StringBuilder lastLines = new StringBuilder();
        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                emit.accept(line);
                if (lastLines.length() < 1200) {
                    lastLines.append(line).append('\n');
                }
            }
        }
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("Helm exited with code " + exitCode + ": " + lastLines.toString().trim());
        }
    }

    private static String sha256Hex(String input) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest((input != null ? input : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            return String.valueOf((input != null ? input : "").hashCode());
        }
    }
}

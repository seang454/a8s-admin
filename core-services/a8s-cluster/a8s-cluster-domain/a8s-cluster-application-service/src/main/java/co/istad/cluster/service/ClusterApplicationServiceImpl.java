package co.istad.cluster.service;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.dto.ClusterCompatibilityReport;
import co.istad.cluster.service.dto.ClusterPreflightReport;
import co.istad.cluster.service.port.input.CreateClusterUseCase;
import co.istad.cluster.service.port.input.DeleteClusterUseCase;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.input.RebootstrapClusterUseCase;
import co.istad.cluster.service.port.output.ArgoCdClusterRegistrationPort;
import co.istad.cluster.service.port.output.ClusterAgentPort;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import co.istad.cluster.service.port.output.ClusterEventPublisherPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class ClusterApplicationServiceImpl implements CreateClusterUseCase, GetClusterUseCase, RebootstrapClusterUseCase, DeleteClusterUseCase {

    private final ClusterRepositoryPort repositoryPort;
    private final ClusterEventPublisherPort eventPublisherPort;

    @Autowired(required = false)
    private ArgoCdClusterRegistrationPort argoCdClusterRegistrationPort;

    @Autowired(required = false)
    private ClusterBootstrapPort clusterBootstrapPort;

    @Autowired(required = false)
    private ClusterAgentPort clusterAgentPort;

    @Value("${a8s.dns.service-url:http://localhost:20268}")
    private String dnsServiceUrl;

    @Value("${a8s.dns.platform-domain:seang.shop}")
    private String defaultPlatformDomain;

    private static final Pattern IPV4_PATTERN = Pattern.compile("\\b((?:\\d{1,3}\\.){3}\\d{1,3})\\b");
    private final HttpClient dnsHttpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public ClusterAggregate createCluster(CreateClusterCommand command) {
        ClusterAggregate cluster = ClusterAggregate.createNew(
                command.workspaceId(),
                command.name(),
                command.provider(),
                command.environment(),
                command.apiServerEndpoint(),
                command.kubeconfigEncrypted(),
                command.defaultIngressDomain(),
                command.storageProvider()
        );
        ClusterAggregate saved = repositoryPort.save(cluster);
        if (eventPublisherPort != null) {
            eventPublisherPort.publishClusterCreated(saved);
        }

        // Run automated bootstrap flow if bootstrapper is available
        executeBootstrapPipeline(saved);
        ensureClusterDomainAndSyncDns(saved);

        return repositoryPort.save(saved);
    }

    private static final UUID PLATFORM_MANAGED_WORKSPACE_ID =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Override
    public ClusterAggregate createAgentCluster(CreateAgentClusterCommand command) {
        return createAgentClusterWithOwnership(command, "BYOC");
    }

    @Override
    public ClusterAggregate createManagedAgentCluster(CreateAgentClusterCommand command) {
        return createAgentClusterWithOwnership(command, "MANAGED");
    }

    private ClusterAggregate createAgentClusterWithOwnership(CreateAgentClusterCommand command, String ownershipType) {
        String agentToken = "a8s_agt_"
                + UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        UUID workspaceId = command.workspaceId() != null ? command.workspaceId() : PLATFORM_MANAGED_WORKSPACE_ID;

        ClusterAggregate cluster = ClusterAggregate.createPendingAgentCluster(
                workspaceId,
                command.name(),
                command.provider(),
                command.environment(),
                command.defaultIngressDomain(),
                command.storageProvider(),
                agentToken
        );
        cluster.setOwnershipType(ownershipType);

        ClusterAggregate saved = repositoryPort.save(cluster);
        if (eventPublisherPort != null) {
            eventPublisherPort.publishClusterCreated(saved);
        }
        log.info("Created pending {} AGENT cluster '{}' ({}) awaiting in-cluster agent connection",
                ownershipType, saved.getName(), saved.getId());
        return saved;
    }

    public ClusterAggregate markAgentClusterConnected(UUID clusterId, String apiServerEndpoint) {
        ClusterAggregate cluster = repositoryPort.findById(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("Cluster not found with ID: " + clusterId));
        if (apiServerEndpoint != null && !apiServerEndpoint.isBlank()) {
            cluster.setApiServerEndpoint(apiServerEndpoint);
        }
        if (cluster.getStatus() == co.istad.cluster.domain.enums.ClusterStatus.PENDING
                || cluster.getStatus() == co.istad.cluster.domain.enums.ClusterStatus.DISCONNECTED) {
            cluster.markConnected();
        }
        ensureClusterDomainAndSyncDns(cluster);
        return repositoryPort.save(cluster);
    }

    public ClusterAggregate markAgentClusterBootstrapping(UUID clusterId, String apiServerEndpoint) {
        ClusterAggregate cluster = repositoryPort.findById(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("Cluster not found with ID: " + clusterId));
        if (apiServerEndpoint != null && !apiServerEndpoint.isBlank()) {
            cluster.setApiServerEndpoint(apiServerEndpoint);
        }
        cluster.markBootstrapping();
        return repositoryPort.save(cluster);
    }

    public ClusterAggregate completeAgentBootstrap(UUID clusterId, boolean success) {
        ClusterAggregate cluster = repositoryPort.findById(clusterId)
                .orElse(null);
        if (cluster == null || cluster.getStatus() == ClusterStatus.DELETING || cluster.getStatus() == ClusterStatus.DECOMMISSIONED) {
            log.info("Skipping completeAgentBootstrap for cluster {} because it is already deleting/deleted.", clusterId);
            return cluster;
        }
        if (success) {
            if (argoCdClusterRegistrationPort != null) {
                try {
                    argoCdClusterRegistrationPort.registerClusterInArgoCd(cluster);
                } catch (Exception ex) {
                    log.warn("Failed to auto-register agent cluster in Argo CD: {}", ex.getMessage());
                }
            }
            cluster.markActive();
            if (eventPublisherPort != null) {
                eventPublisherPort.publishClusterActivated(cluster);
            }
            log.info("Agent cluster '{}' ({}) successfully bootstrapped and ACTIVE!", cluster.getName(), clusterId);
        } else {
            cluster.markDegraded();
            log.warn("Agent cluster '{}' ({}) bootstrap failed -> DEGRADED", cluster.getName(), clusterId);
        }
        return repositoryPort.save(cluster);
    }

    @Override
    public ClusterCompatibilityReport rebootstrapCluster(UUID clusterId) {
        ClusterAggregate cluster = repositoryPort.findById(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("Cluster not found with ID: " + clusterId));

        log.info("User triggered manual rebootstrap for cluster '{}' ({})", cluster.getName(), clusterId);
        return executeBootstrapPipeline(cluster);
    }

    @Override
    public void deleteCluster(UUID clusterId) {
        ClusterAggregate cluster = repositoryPort.findById(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("Cluster not found with ID: " + clusterId));

        log.info("Marking cluster '{}' ({}) as DELETING, cancelling any active bootstrap, and running ordered teardown...", cluster.getName(), clusterId);

        // 1. Mark DELETING in DB so UI keeps showing teardown status until cleanup completes
        cluster.markDeleting();
        repositoryPort.save(cluster);

        // 2. Cancel any in-flight bootstrap pipeline so it stops creating resources immediately
        if (clusterBootstrapPort != null) {
            clusterBootstrapPort.cancelBootstrap(clusterId);
        }

        // 3. Perform ArgoCD unregister + ordered Kubernetes teardown, then delete DB record once clean
        java.util.function.Consumer<String> agentLog = msg -> {
            if (clusterAgentPort != null && msg != null) {
                clusterAgentPort.appendLog(clusterId, msg);
            }
        };
        agentLog.accept("Starting cluster deletion & teardown for '" + cluster.getName() + "'...");
        Thread.ofVirtual().name("cluster-teardown-" + clusterId).start(() -> {
            try {
                try {
                    if (argoCdClusterRegistrationPort != null) {
                        agentLog.accept("[1/3] Unregistering cluster from Argo CD...");
                        argoCdClusterRegistrationPort.unregisterClusterFromArgoCd(cluster);
                    }
                } catch (Exception ex) {
                    log.warn("Best-effort ArgoCD unregister failed for cluster {}: {}", clusterId, ex.getMessage());
                    agentLog.accept("WARN: Argo CD unregister skipped (" + ex.getMessage() + ")");
                }

                try {
                    if ("AGENT".equalsIgnoreCase(cluster.getConnectionMode())) {
                        if (clusterBootstrapPort != null) {
                            clusterBootstrapPort.teardownBootstrappedResources(cluster, agentLog);
                        } else if (clusterAgentPort != null) {
                            boolean sent = clusterAgentPort.dispatchTeardown(clusterId);
                            log.info("Teardown command dispatched to agent for cluster {}: {}", clusterId, sent);
                            agentLog.accept("Dispatched teardown command to agent (" + sent + ").");
                        }
                    } else if (clusterBootstrapPort != null && cluster.getKubeconfigEncrypted() != null
                            && !cluster.getKubeconfigEncrypted().isBlank()) {
                        clusterBootstrapPort.teardownBootstrappedResources(cluster, agentLog);
                    }
                } catch (Exception ex) {
                    log.warn("Best-effort teardown failed for cluster {}: {}", clusterId, ex.getMessage());
                    agentLog.accept("WARN: Teardown encountered an error (" + ex.getMessage() + ")");
                }
            } finally {
                agentLog.accept("Cluster teardown finished. Removing cluster record...");
                cleanupClusterWildcardDns(clusterId);
                cluster.markDecommissioned();
                repositoryPort.deleteById(clusterId);
                log.info("Cluster '{}' ({}) teardown finished and removed from database.", cluster.getName(), clusterId);
            }
        });
    }

    private ClusterCompatibilityReport executeBootstrapPipeline(ClusterAggregate cluster) {
        if (clusterBootstrapPort == null) {
            log.info("No ClusterBootstrapPort available. Defaulting cluster '{}' to ACTIVE.", cluster.getName());
            cluster.markActive();
            return new ClusterCompatibilityReport(true, "ACTIVE", List.of(), "No automated bootstrap port configured.");
        }

        // 1. Preflight Sizing
        ClusterPreflightReport preflight = clusterBootstrapPort.runPreflightSizing(cluster);
        log.info("Cluster '{}' preflight result: {}", cluster.getName(), preflight.summary());

        // 2. Safe Read-Only Compatibility Inspection Gate
        ClusterCompatibilityReport compatibility = clusterBootstrapPort.inspectCompatibility(cluster);
        log.info("Cluster '{}' compatibility status: {}", cluster.getName(), compatibility.overallStatus());

        if (!compatibility.canProceed()) {
            log.warn("Cluster '{}' has configuration conflicts! Pausing without modifying remote cluster.", cluster.getName());
            cluster.pauseDueToConflict(compatibility.recommendation());
            return compatibility;
        }

        // 3. Idempotent Install of Missing Components
        cluster.markBootstrapping();
        boolean success = clusterBootstrapPort.executeIdempotentBootstrap(cluster, compatibility);

        if (success) {
            // 4. Argo CD Multi-Cluster Registration
            if (argoCdClusterRegistrationPort != null) {
                try {
                    log.info("Auto-registering imported cluster '{}' ({}) into central Argo CD", cluster.getName(), cluster.getApiServerEndpoint());
                    argoCdClusterRegistrationPort.registerClusterInArgoCd(cluster);
                } catch (Exception ex) {
                    log.warn("Failed to auto-register cluster in Argo CD: {}. Cluster creation will still succeed.", ex.getMessage());
                }
            }

            cluster.markActive();
            if (eventPublisherPort != null) {
                eventPublisherPort.publishClusterActivated(cluster);
            }
            log.info("Cluster '{}' successfully activated and ready for microservices and databases!", cluster.getName());
        } else {
            cluster.markDegraded();
        }

        return compatibility;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ClusterAggregate> getClusterById(UUID id) {
        return repositoryPort.findById(id);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<ClusterAggregate> getClusterByAgentToken(String agentToken) {
        return repositoryPort.findByAgentToken(agentToken);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ClusterAggregate> getClustersByWorkspaceId(UUID workspaceId) {
        return repositoryPort.findAllByWorkspaceId(workspaceId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ClusterAggregate> getAllClusters() {
        return repositoryPort.findAll();
    }

    private void ensureClusterDomainAndSyncDns(ClusterAggregate cluster) {
        if (cluster == null || cluster.getId() == null) {
            return;
        }
        String baseDomain = (defaultPlatformDomain != null && !defaultPlatformDomain.isBlank())
                ? defaultPlatformDomain.trim()
                : "seang.shop";
        String clusterDomain = cluster.getDefaultIngressDomain();
        if (clusterDomain == null || clusterDomain.isBlank()) {
            String shortId = cluster.getId().toString().replace("-", "").substring(0, 8);
            clusterDomain = "c-" + shortId + "." + baseDomain;
            cluster.setDefaultIngressDomain(clusterDomain);
        }

        String publicIp = extractPublicIpv4(cluster.getApiServerEndpoint());
        if (publicIp == null) {
            log.debug("No public IPv4 detected for cluster '{}' (endpoint={}); skipping automatic Cloudflare wildcard DNS sync.",
                    cluster.getName(), cluster.getApiServerEndpoint());
            return;
        }

        try {
            String url = dnsServiceUrl.replaceAll("/+$", "") + "/api/v1/dns-records/cluster-wildcard";
            String json = String.format(
                    "{\"workspaceId\":\"%s\",\"clusterId\":\"%s\",\"clusterDomain\":\"%s\",\"targetIp\":\"%s\"}",
                    cluster.getWorkspaceId(),
                    cluster.getId(),
                    clusterDomain.replace("\"", ""),
                    publicIp
            );
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpResponse<String> resp = dnsHttpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                log.info("Auto-synced Cloudflare wildcard DNS *.{} -> {} for cluster '{}'",
                        clusterDomain, publicIp, cluster.getName());
            } else {
                log.warn("DNS service returned HTTP {} when syncing *.{} -> {}: {}",
                        resp.statusCode(), clusterDomain, publicIp, resp.body());
            }
        } catch (Exception ex) {
            log.warn("Best-effort Cloudflare wildcard DNS sync skipped for cluster '{}' (*.{} -> {}): {}",
                    cluster.getName(), clusterDomain, publicIp, ex.getMessage());
        }
    }

    private void cleanupClusterWildcardDns(UUID clusterId) {
        if (clusterId == null) {
            return;
        }
        try {
            String url = dnsServiceUrl.replaceAll("/+$", "") + "/api/v1/dns-records/cluster/" + clusterId;
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .DELETE()
                    .build();
            dnsHttpClient.send(req, HttpResponse.BodyHandlers.ofString());
            log.info("Requested Cloudflare DNS cleanup for cluster {}", clusterId);
        } catch (Exception ex) {
            log.debug("Best-effort DNS cleanup skipped for cluster {}: {}", clusterId, ex.getMessage());
        }
    }

    private static String extractPublicIpv4(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            return null;
        }
        Matcher m = IPV4_PATTERN.matcher(endpoint);
        if (!m.find()) {
            return null;
        }
        String ip = m.group(1);
        if (ip.startsWith("127.") || ip.startsWith("10.") || ip.startsWith("192.168.") || ip.startsWith("0.")) {
            return null;
        }
        return ip;
    }
}

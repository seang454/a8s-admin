package co.istad.cluster.application.scheduler;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Periodically polls Kubernetes PolicyReport CRDs (wgpolicyk8s.io/v1alpha2) from connected
 * clusters over the A8S Agent gRPC tunnel (or direct kubeconfig) and syncs them into
 * a8s-security-scanner — eliminating the need for external per-cluster CronJobs.
 */
@Component
@EnableScheduling
public class SecurityPolicySyncScheduler {

    private static final Logger log = LoggerFactory.getLogger(SecurityPolicySyncScheduler.class);

    private final GetClusterUseCase getClusterUseCase;
    private final ClusterBootstrapPort clusterBootstrapPort;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Value("${a8s.security-scanner.base-url:http://localhost:20274}")
    private String securityScannerBaseUrl;

    @Value("${a8s.runtime-security.webhook-token:}")
    private String securityWebhookToken;

    @Value("${a8s.security-sync.enabled:true}")
    private boolean syncEnabled;

    @Value("${a8s.dns.service-url:http://localhost:20268}")
    private String dnsServiceUrl;

    @Value("${a8s.dns.platform-domain:seang.shop}")
    private String defaultPlatformDomain;

    private final java.util.Set<java.util.UUID> dnsSyncedClusters = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public SecurityPolicySyncScheduler(
            GetClusterUseCase getClusterUseCase,
            @Autowired(required = false) ClusterBootstrapPort clusterBootstrapPort
    ) {
        this.getClusterUseCase = getClusterUseCase;
        this.clusterBootstrapPort = clusterBootstrapPort;
    }

    @Scheduled(
            fixedDelayString = "${a8s.security-sync.interval-ms:120000}",
            initialDelayString = "${a8s.security-sync.initial-delay-ms:45000}"
    )
    public void syncAllConnectedClusters() {
        if (!syncEnabled || clusterBootstrapPort == null) {
            return;
        }
        List<ClusterAggregate> clusters;
        try {
            clusters = getClusterUseCase.getAllClusters();
        } catch (Exception ex) {
            log.debug("Skipping scheduled policy sync — could not list clusters: {}", ex.getMessage());
            return;
        }
        if (clusters == null || clusters.isEmpty()) {
            return;
        }

        String endpoint = (securityScannerBaseUrl != null && !securityScannerBaseUrl.isBlank()
                ? securityScannerBaseUrl.replaceAll("/+$", "")
                : "http://localhost:20274") + "/api/v1/security/policy-reports/webhook";

        for (ClusterAggregate cluster : clusters) {
            if (cluster.getStatus() == ClusterStatus.DELETING || cluster.getStatus() == ClusterStatus.CLEANUP_FAILED) {
                continue; // syncing would put back what the removal is taking away
            }
            try {
                ensureClusterWildcardDnsSynced(cluster);
            } catch (Exception ex) {
                log.debug("Skipping scheduled wildcard DNS sync for cluster '{}': {}",
                        cluster != null ? cluster.getName() : "unknown", ex.getMessage());
            }
            try {
                clusterBootstrapPort.syncRegistryPullSecrets(cluster);
            } catch (Exception ex) {
                log.debug("Skipping scheduled registry pull secret sync for cluster '{}': {}",
                        cluster != null ? cluster.getName() : "unknown", ex.getMessage());
            }
            try {
                List<Map<String, Object>> reports = clusterBootstrapPort.fetchKyvernoPolicyReports(cluster);
                if (reports == null || reports.isEmpty()) continue;

                int synced = 0;
                for (Map<String, Object> report : reports) {
                    String json = objectMapper.writeValueAsString(report);
                    HttpRequest.Builder req = HttpRequest.newBuilder()
                            .uri(URI.create(endpoint))
                            .timeout(Duration.ofSeconds(8))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(json));
                    if (securityWebhookToken != null && !securityWebhookToken.isBlank()) {
                        req.header("X-A8S-Runtime-Token", securityWebhookToken);
                    }
                    HttpResponse<Void> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.discarding());
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        synced++;
                    }
                }
                if (synced > 0) {
                    log.info("Synced {} namespace PolicyReport(s) from cluster '{}' to security-scanner.", synced, cluster.getName());
                }
            } catch (Exception ex) {
                log.debug("Scheduled PolicyReport sync skipped for cluster '{}': {}", cluster.getName(), ex.getMessage());
            }
        }
    }

    private void ensureClusterWildcardDnsSynced(ClusterAggregate cluster) {
        if (cluster == null || cluster.getId() == null || dnsSyncedClusters.contains(cluster.getId())) {
            return;
        }
        String publicIp = clusterBootstrapPort.detectClusterPublicIp(cluster);
        if (publicIp == null || publicIp.isBlank()) {
            return;
        }
        // Never overwrite DNS with an outbound-only Cloud NAT IP that drops inbound HTTP/HTTPS
        if (!isPortReachable(publicIp, 80, 2000) && !isPortReachable(publicIp, 443, 2000)) {
            log.debug("Skipping automatic wildcard DNS sync for '{}': detected IP {} is not reachable on port 80/443 (likely outbound-only NAT).",
                    cluster.getName(), publicIp);
            return;
        }
        String baseDomain = (defaultPlatformDomain != null && !defaultPlatformDomain.isBlank())
                ? defaultPlatformDomain.trim()
                : "seang.shop";
        String clusterDomain = cluster.getDefaultIngressDomain();
        if (clusterDomain == null || clusterDomain.isBlank() || clusterDomain.equalsIgnoreCase(baseDomain)) {
            String shortId = cluster.getId().toString().replace("-", "").substring(0, 8);
            clusterDomain = "c-" + shortId + "." + baseDomain;
        }
        try {
            String url = (dnsServiceUrl != null && !dnsServiceUrl.isBlank()
                    ? dnsServiceUrl.replaceAll("/+$", "")
                    : "http://localhost:20268") + "/api/v1/dns-records/cluster-wildcard";
            Map<String, Object> body = Map.of(
                    "workspaceId", cluster.getWorkspaceId() != null ? cluster.getWorkspaceId().toString() : cluster.getId().toString(),
                    "clusterId", cluster.getId().toString(),
                    "clusterDomain", clusterDomain,
                    "targetIp", publicIp
            );
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                dnsSyncedClusters.add(cluster.getId());
                log.info("Auto-synced Cloudflare wildcard DNS *.{} -> {} for cluster '{}'.",
                        clusterDomain, publicIp, cluster.getName());
            } else {
                log.debug("DNS wildcard sync for '{}' returned HTTP {}: {}", cluster.getName(), resp.statusCode(), resp.body());
            }
        } catch (Exception ex) {
            log.debug("Could not sync wildcard DNS for cluster '{}': {}", cluster.getName(), ex.getMessage());
        }
    }

    private static boolean isPortReachable(String ip, int port, int timeoutMs) {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Exception ex) {
            return false;
        }
    }
}

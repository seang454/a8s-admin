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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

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

    /** Where each cluster's DNS record points, as last written by this run of the service. */
    private final Map<UUID, String> dnsTargets = new ConcurrentHashMap<>();
    /** The last reason a record could not be written, so the log says it once and not every two minutes. */
    private final Map<UUID, String> dnsProblems = new ConcurrentHashMap<>();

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
                syncWildcardDns(cluster);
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

    /** Points *.&lt;cluster domain&gt; at an address where the cluster really answers, and follows it when that changes. */
    void syncWildcardDns(ClusterAggregate cluster) {
        if (cluster == null || cluster.getId() == null) return;
        String base = defaultPlatformDomain != null && !defaultPlatformDomain.isBlank() ? defaultPlatformDomain.trim() : "seang.shop";
        String domain = cluster.getDefaultIngressDomain();
        if (domain == null || domain.isBlank() || domain.equalsIgnoreCase(base)) {
            domain = "c-" + cluster.getId().toString().replace("-", "").substring(0, 8) + "." + base;
        } else if (!domain.toLowerCase(java.util.Locale.ROOT).endsWith("." + base.toLowerCase(java.util.Locale.ROOT))) {
            return; // the owner's own domain: only they can change its DNS
        }

        Set<String> known = clusterBootstrapPort.publicAddresses(cluster);
        if (known == null || known.isEmpty()) {
            dnsProblem(cluster, domain, "no public IP address was found for the cluster");
            return;
        }
        String current = dnsTargets.get(cluster.getId());
        if (current != null && known.contains(current) && (opens(current, 443) || opens(current, 80))) return;
        // Apps need HTTPS, and Let's Encrypt needs HTTP to issue the certificate for it: best is an address with both
        String target = known.stream().filter(ip -> opens(ip, 443) && opens(ip, 80)).findFirst()
                .or(() -> known.stream().filter(ip -> opens(ip, 443) || opens(ip, 80)).findFirst()).orElse(null);
        if (target == null) {
            dnsProblem(cluster, domain, "ports 80 and 443 are closed on " + String.join(", ", known));
            return;
        }
        try {
            String url = (dnsServiceUrl != null && !dnsServiceUrl.isBlank()
                    ? dnsServiceUrl.replaceAll("/+$", "") : "http://localhost:20268") + "/api/v1/dns-records/cluster-wildcard";
            Map<String, Object> body = Map.of(
                    "workspaceId", String.valueOf(cluster.getWorkspaceId() != null ? cluster.getWorkspaceId() : cluster.getId()),
                    "clusterId", cluster.getId().toString(),
                    "clusterDomain", domain,
                    "targetIp", target);
            HttpResponse<String> answer = httpClient.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build(), HttpResponse.BodyHandlers.ofString());
            if (answer.statusCode() / 100 != 2) {
                dnsProblem(cluster, domain, "the DNS service answered HTTP " + answer.statusCode() + " " + answer.body());
                return;
            }
            dnsTargets.put(cluster.getId(), target);
            dnsProblems.remove(cluster.getId());
            log.info("DNS record *.{} now points to {} for cluster '{}'{}", domain, target, cluster.getName(),
                    current != null ? " (was " + current + ")" : "");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            dnsProblem(cluster, domain, "the DNS service could not be reached: " + ex.getMessage());
        }
    }

    private void dnsProblem(ClusterAggregate cluster, String domain, String reason) {
        if (!reason.equals(dnsProblems.put(cluster.getId(), reason))) {
            log.warn("Apps on cluster '{}' cannot be opened yet. The DNS record *.{} was not written: {}", cluster.getName(), domain, reason);
        }
    }

    boolean opens(String ip, int port) {
        return isPortReachable(ip, port, 2000);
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

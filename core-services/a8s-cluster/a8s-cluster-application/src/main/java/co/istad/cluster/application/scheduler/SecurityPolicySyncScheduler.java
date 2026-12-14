package co.istad.cluster.application.scheduler;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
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
}

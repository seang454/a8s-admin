package co.istad.cluster.application.agent;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.ClusterApplicationServiceImpl;
import co.istad.cluster.service.dto.ArgoCdAgentStatusInfo;
import co.istad.cluster.service.dto.ClusterAlertPayload;
import co.istad.cluster.service.dto.ClusterCompatibilityReport;
import co.istad.cluster.service.dto.ClusterPreflightReport;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import co.istad.cluster.service.port.output.ClusterEventPublisherPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Component
@RequiredArgsConstructor
@Slf4j
public class AgentWebSocketHandler extends TextWebSocketHandler {

    private static final String ATTR_CLUSTER_ID = "clusterId";

    private final GetClusterUseCase getClusterUseCase;
    private final ClusterApplicationServiceImpl clusterApplicationService;
    private final ClusterBootstrapPort clusterBootstrapPort;
    private final ClusterRepositoryPort clusterRepositoryPort;
    private final ClusterEventPublisherPort clusterEventPublisherPort;
    private final AgentSessionRegistry sessionRegistry;
    private final ObjectMapper objectMapper;
    private final Set<UUID> inFlightBootstraps = ConcurrentHashMap.newKeySet();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String token = extractToken(session);
        if (token == null || token.isBlank()) {
            log.warn("Rejected agent WebSocket connection {}: missing token", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Missing agent token"));
            return;
        }

        Optional<ClusterAggregate> clusterOpt = getClusterUseCase.getClusterByAgentToken(token);
        if (clusterOpt.isEmpty()) {
            log.warn("Rejected agent WebSocket connection {}: invalid token", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION.withReason("Invalid agent token"));
            return;
        }

        ClusterAggregate cluster = clusterOpt.get();
        session.getAttributes().put(ATTR_CLUSTER_ID, cluster.getId());
        sessionRegistry.registerSession(cluster.getId(), session);

        log.info("Agent WebSocket authenticated for cluster '{}' ({})", cluster.getName(), cluster.getId());

        if (cluster.getStatus() == ClusterStatus.PENDING || cluster.getStatus() == ClusterStatus.DISCONNECTED) {
            clusterApplicationService.markAgentClusterConnected(cluster.getId(), cluster.getApiServerEndpoint());
            sessionRegistry.appendLog(cluster.getId(), "Agent connected! Waiting for you to click 'Start Bootstrap'.");
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        UUID clusterId = (UUID) session.getAttributes().get(ATTR_CLUSTER_ID);
        if (clusterId == null) {
            return;
        }

        Map<String, Object> msg = objectMapper.readValue(message.getPayload(), new TypeReference<>() {});
        String type = String.valueOf(msg.getOrDefault("type", ""));

        switch (type) {
            case "AGENT_HELLO" -> {
                String k8sVersion = String.valueOf(msg.getOrDefault("k8sVersion", "unknown"));
                String apiEndpoint = String.valueOf(msg.getOrDefault("apiServerEndpoint", "https://kubernetes.default.svc"));
                clusterApplicationService.markAgentClusterConnected(clusterId, apiEndpoint);
                sessionRegistry.appendLog(clusterId, "Handshake OK (Kubernetes " + k8sVersion + "). Ready for bootstrap.");

                // Zero-touch auto-bootstrap for provisioned SELL clusters
                getClusterUseCase.getClusterById(clusterId).ifPresent(cluster -> {
                    boolean isSellCluster = "SELL".equalsIgnoreCase(cluster.getPlanTierTag());
                    boolean needsBootstrap = cluster.getStatus() != ClusterStatus.ACTIVE
                            && cluster.getStatus() != ClusterStatus.BOOTSTRAPPING
                            && cluster.getStatus() != ClusterStatus.DELETING
                            && cluster.getStatus() != ClusterStatus.CLEANUP_FAILED;
                    if (isSellCluster && needsBootstrap && inFlightBootstraps.add(clusterId)) {
                        sessionRegistry.appendLog(clusterId, "Auto-bootstrap triggered for provisioned SELL cluster...");
                        triggerBootstrap(cluster);
                    }
                });
            }
            case "BOOTSTRAP_LOG" -> {
                String logLine = String.valueOf(msg.getOrDefault("message", ""));
                sessionRegistry.appendLog(clusterId, logLine);
            }
            case "BOOTSTRAP_RESULT" -> {
                boolean success = Boolean.parseBoolean(String.valueOf(msg.getOrDefault("success", "false")));
                String summary = String.valueOf(msg.getOrDefault("message", ""));
                sessionRegistry.appendLog(clusterId, (success ? "SUCCESS: " : "FAILED: ") + summary);
                clusterApplicationService.completeAgentBootstrap(clusterId, success);
            }
            case "PING" -> {
                sessionRegistry.sendMessage(clusterId, Map.of("type", "PONG"));
            }
            case "K8S_API_RESPONSE" -> {
                String requestId = String.valueOf(msg.getOrDefault("requestId", ""));
                int statusCode = Integer.parseInt(String.valueOf(msg.getOrDefault("statusCode", "500")));
                String body = String.valueOf(msg.getOrDefault("body", "{}"));
                sessionRegistry.resolveApiResponse(requestId, statusCode, body);
            }
            case "HELM_COMMAND_RESULT" -> {
                String requestId = String.valueOf(msg.getOrDefault("requestId", ""));
                boolean success = Boolean.parseBoolean(String.valueOf(msg.getOrDefault("success", "false")));
                String output = String.valueOf(msg.getOrDefault("output", ""));
                sessionRegistry.resolveHelmCommandResult(requestId, success, output);
            }
            default -> log.debug("Unhandled agent message type '{}' from cluster {}", type, clusterId);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        UUID clusterId = (UUID) session.getAttributes().get(ATTR_CLUSTER_ID);
        if (clusterId != null) {
            sessionRegistry.removeSession(clusterId, session);
            sessionRegistry.appendLog(clusterId, "Agent disconnected (" + status.getCode() + ")");
            log.info("Agent WebSocket disconnected for cluster {}: {}", clusterId, status);
        }
    }

    public boolean triggerBootstrap(UUID clusterId) {
        if (!sessionRegistry.isConnected(clusterId)) {
            return false;
        }
        ClusterAggregate cluster = getClusterUseCase.getClusterById(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("Cluster not found: " + clusterId));
        if (cluster.getStatus() == ClusterStatus.DELETING) {
            return false; // would reinstall what is being removed
        }
        triggerBootstrap(cluster);
        return true;
    }

    private void triggerBootstrap(ClusterAggregate cluster) {
        UUID clusterId = cluster.getId();
        inFlightBootstraps.add(clusterId);
        clusterApplicationService.markAgentClusterBootstrapping(clusterId, cluster.getApiServerEndpoint());
        sessionRegistry.appendLog(clusterId, "Starting full Fabric8 bootstrap pipeline over agent WebSocket proxy...");

        Thread.startVirtualThread(() -> {
            try {
                sessionRegistry.appendLog(clusterId, "[1/4] Running preflight sizing analysis...");
                ClusterPreflightReport preflight = clusterBootstrapPort.runPreflightSizing(cluster);
                sessionRegistry.appendLog(clusterId, "Preflight: " + preflight.summary());

                sessionRegistry.appendLog(clusterId, "[2/4] Inspecting cluster compatibility...");
                ClusterCompatibilityReport compat = clusterBootstrapPort.inspectCompatibility(cluster);
                if (compat.components() != null) {
                    compat.components().forEach(c ->
                            sessionRegistry.appendLog(clusterId, "  - " + c.componentName() + ": " + c.state() + " (" + c.message() + ")")
                    );
                }

                if (!compat.canProceed()) {
                    sessionRegistry.appendLog(clusterId, "FAILED: " + compat.recommendation());
                    clusterApplicationService.completeAgentBootstrap(clusterId, false);
                    return;
                }

                sessionRegistry.appendLog(clusterId, "[3/4] Executing idempotent bootstrap (namespaces, identity, storage, telemetry shippers)...");
                boolean success = clusterBootstrapPort.executeIdempotentBootstrap(cluster, compat);
                if (clusterBootstrapPort.isBootstrapCancelled(clusterId)) {
                    sessionRegistry.appendLog(clusterId, "CANCELLED: Bootstrap aborted because cluster is being deleted.");
                    return;
                }
                sessionRegistry.appendLog(
                        clusterId,
                        success
                                ? "SUCCESS: Full cluster bootstrap completed and ready."
                                : "FAILED: Bootstrap encountered errors. Check a8s-cluster logs."
                );
                if (success && cluster.getStorageProvider() == co.istad.cluster.domain.enums.StorageProvider.LONGHORN
                        && cluster.getDefaultIngressDomain() != null && !cluster.getDefaultIngressDomain().isBlank()) {
                    sessionRegistry.appendLog(clusterId, "Longhorn UI URL: http://longhorn." + cluster.getDefaultIngressDomain());
                }
                ClusterAggregate updated = clusterApplicationService.completeAgentBootstrap(clusterId, success);
                if (updated == null || updated.getStatus() == co.istad.cluster.domain.enums.ClusterStatus.DELETING) {
                    return;
                }

                // [4/4] Auto-connect Argo CD Agent after bootstrap succeeds (graceful fallback if hub is unreachable)
                if (success && !"CONNECTED".equalsIgnoreCase(cluster.getArgocdAgentStatus())) {
                    try {
                        sessionRegistry.appendLog(clusterId, "[4/4] Connecting Argo CD Agent automatically...");
                        ArgoCdAgentStatusInfo argoInfo = clusterBootstrapPort.connectArgoCdAgent(cluster);
                        getClusterUseCase.getClusterById(clusterId).ifPresent(fresh -> {
                            fresh.setArgocdAgentStatus(argoInfo.status());
                            if ("CONNECTED".equalsIgnoreCase(argoInfo.status()) || "CONNECTING".equalsIgnoreCase(argoInfo.status())) {
                                fresh.setArgocdAgentConnectedAt(Instant.now());
                            }
                            clusterRepositoryPort.save(fresh);
                        });
                        sessionRegistry.appendLog(clusterId, "Argo CD Agent: " + argoInfo.status() + " (" + argoInfo.message() + ")");
                    } catch (Exception argoEx) {
                        log.warn("Auto-connect Argo CD Agent skipped/failed for cluster {} (cluster remains ACTIVE): {}", clusterId, argoEx.getMessage());
                        sessionRegistry.appendLog(clusterId, "WARN: Auto-connect Argo CD Agent failed (" + argoEx.getMessage() + "). You can retry from Cluster Management.");
                    }
                }
            } catch (Exception ex) {
                log.error("Full agent-proxy bootstrap failed for cluster {}: {}", clusterId, ex.getMessage(), ex);
                sessionRegistry.appendLog(clusterId, "FAILED: " + ex.getMessage());
                clusterApplicationService.completeAgentBootstrap(clusterId, false);
                clusterEventPublisherPort.publishClusterAlertFired(new ClusterAlertPayload(
                        cluster.getWorkspaceId(),
                        clusterId,
                        cluster.getName(),
                        "SELL".equalsIgnoreCase(cluster.getPlanTierTag()) ? "PLATFORM" : "BYOC",
                        "LIFECYCLE",
                        "CRITICAL",
                        "BOOTSTRAP_FAILED",
                        "Cluster Bootstrap Failed",
                        "Bootstrap pipeline failed for cluster '" + cluster.getName() + "': " + ex.getMessage()
                ));
            } finally {
                inFlightBootstraps.remove(clusterId);
            }
        });
    }

    private String extractToken(WebSocketSession session) {
        String authHeader = session.getHandshakeHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring(7).trim();
        }
        URI uri = session.getUri();
        if (uri != null && uri.getQuery() != null) {
            for (String param : uri.getQuery().split("&")) {
                if (param.startsWith("token=")) {
                    return param.substring("token=".length()).trim();
                }
            }
        }
        return null;
    }
}

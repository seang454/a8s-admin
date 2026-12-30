package co.istad.cluster.application.agent;

import co.istad.cluster.grpc.HelmCommand;
import co.istad.cluster.grpc.K8sApiRequest;
import co.istad.cluster.grpc.ServerMessage;
import co.istad.cluster.grpc.TeardownCommand;
import co.istad.cluster.service.port.output.AgentProxyPort;
import co.istad.cluster.service.port.output.ClusterAgentPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@RequiredArgsConstructor
@Slf4j
public class AgentSessionRegistry implements ClusterAgentPort, AgentProxyPort {

    private static final int MAX_LOG_LINES = 100;
    private static final int PROXY_TIMEOUT_SECONDS = 120; // Increased: Longhorn assets are large

    private final ObjectMapper objectMapper;
    private final Map<UUID, WebSocketSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<UUID, StreamObserver<ServerMessage>> activeGrpcStreams = new ConcurrentHashMap<>();
    private final Map<UUID, String> agentRemoteIps = new ConcurrentHashMap<>();
    private final Map<UUID, List<String>> clusterLogs = new ConcurrentHashMap<>();

    /** Pending K8S_API_REQUEST futures keyed by requestId */
    private final Map<String, CompletableFuture<K8sApiResponse>> pendingRequests = new ConcurrentHashMap<>();
    /** Pending HELM_COMMAND futures keyed by requestId */
    private final Map<String, CompletableFuture<AgentProxyPort.HelmCommandResult>> pendingHelmCommands = new ConcurrentHashMap<>();
    private final AtomicInteger requestCounter = new AtomicInteger(0);

    public record K8sApiResponse(int statusCode, String body, byte[] rawBody, String contentType) {
        public K8sApiResponse(int statusCode, String body) {
            this(statusCode, body, body != null ? body.getBytes(java.nio.charset.StandardCharsets.UTF_8) : new byte[0], null);
        }
    }

    public void registerSession(UUID clusterId, WebSocketSession session) {
        activeSessions.put(clusterId, session);
        appendLog(clusterId, "Agent connected from remote cluster (session " + session.getId() + ")");
    }

    public void removeSession(UUID clusterId, WebSocketSession session) {
        activeSessions.computeIfPresent(clusterId, (id, existing) ->
                existing.getId().equals(session.getId()) ? null : existing);
    }

    public void registerGrpcStream(UUID clusterId, StreamObserver<ServerMessage> observer) {
        activeGrpcStreams.put(clusterId, observer);
        appendLog(clusterId, "Agent connected from remote cluster via gRPC stream");
    }

    public void setAgentRemoteIp(UUID clusterId, String remoteIp) {
        if (clusterId != null && remoteIp != null && !remoteIp.isBlank()) {
            agentRemoteIps.put(clusterId, remoteIp.trim());
        }
    }

    @Override
    public String getAgentRemoteIp(UUID clusterId) {
        return clusterId != null ? agentRemoteIps.get(clusterId) : null;
    }

    public void removeGrpcStream(UUID clusterId, StreamObserver<ServerMessage> observer) {
        activeGrpcStreams.computeIfPresent(clusterId, (id, existing) ->
                existing == observer ? null : existing);
        if (!activeGrpcStreams.containsKey(clusterId)) {
            failExecSessionsFor(clusterId, "Agent disconnected.");
        }
    }

    // ------------------------------------------------------------------
    // Interactive pod exec sessions (bidirectional over the gRPC tunnel)
    // ------------------------------------------------------------------

    public interface ExecListener {
        void onOutput(byte[] data);

        void onClosed(String error);
    }

    private record ExecSessionRef(UUID clusterId, ExecListener listener) {}

    private final Map<String, ExecSessionRef> execSessions = new ConcurrentHashMap<>();

    public int execSessionCount(UUID clusterId) {
        int count = 0;
        for (ExecSessionRef ref : execSessions.values()) {
            if (ref.clusterId().equals(clusterId)) count++;
        }
        return count;
    }

    public boolean supportsExec(UUID clusterId) {
        return activeGrpcStreams.containsKey(clusterId);
    }

    public boolean openExec(UUID clusterId, String sessionId, String namespace, String pod, String container,
                            List<String> command, ExecListener listener) {
        return openExec(clusterId, sessionId, namespace, pod, container, command, true, listener);
    }

    /** @param terminal for people; a program gets its output unchanged without one */
    public boolean openExec(UUID clusterId, String sessionId, String namespace, String pod, String container,
                            List<String> command, boolean terminal, ExecListener listener) {
        if (!supportsExec(clusterId)) return false;
        execSessions.put(sessionId, new ExecSessionRef(clusterId, listener));
        boolean sent = sendGrpcMessage(clusterId, ServerMessage.newBuilder()
                .setExecOpen(co.istad.cluster.grpc.ExecOpen.newBuilder()
                        .setSessionId(sessionId)
                        .setNamespace(namespace)
                        .setPod(pod)
                        .setContainer(container == null ? "" : container)
                        .addAllCommand(command == null ? List.of() : command)
                        .setTty(terminal)
                        .build())
                .build());
        if (!sent) execSessions.remove(sessionId);
        return sent;
    }

    public void sendExecInput(UUID clusterId, String sessionId, byte[] data) {
        sendGrpcMessage(clusterId, ServerMessage.newBuilder()
                .setExecInput(co.istad.cluster.grpc.ExecInput.newBuilder()
                        .setSessionId(sessionId)
                        .setData(com.google.protobuf.ByteString.copyFrom(data))
                        .build())
                .build());
    }

    public void resizeExec(UUID clusterId, String sessionId, int cols, int rows) {
        sendGrpcMessage(clusterId, ServerMessage.newBuilder()
                .setExecResize(co.istad.cluster.grpc.ExecResize.newBuilder()
                        .setSessionId(sessionId).setCols(cols).setRows(rows).build())
                .build());
    }

    public void closeExec(UUID clusterId, String sessionId) {
        if (execSessions.remove(sessionId) != null) {
            sendGrpcMessage(clusterId, ServerMessage.newBuilder()
                    .setExecClose(co.istad.cluster.grpc.ExecClose.newBuilder().setSessionId(sessionId).build())
                    .build());
        }
    }

    public void handleExecOutput(String sessionId, byte[] data, boolean closed, String error) {
        ExecSessionRef ref = execSessions.get(sessionId);
        if (ref == null) return;
        if (data != null && data.length > 0) {
            ref.listener().onOutput(data);
        }
        if (closed) {
            execSessions.remove(sessionId);
            ref.listener().onClosed(error);
        }
    }

    private void failExecSessionsFor(UUID clusterId, String reason) {
        for (Map.Entry<String, ExecSessionRef> e : execSessions.entrySet()) {
            if (e.getValue().clusterId().equals(clusterId) && execSessions.remove(e.getKey(), e.getValue())) {
                e.getValue().listener().onClosed(reason);
            }
        }
    }

    @Override
    public boolean isAgentConnected(UUID clusterId) {
        return isConnected(clusterId);
    }

    public boolean isConnected(UUID clusterId) {
        if (activeGrpcStreams.containsKey(clusterId)) {
            return true;
        }
        WebSocketSession session = activeSessions.get(clusterId);
        return session != null && session.isOpen();
    }

    public boolean sendGrpcMessage(UUID clusterId, ServerMessage message) {
        StreamObserver<ServerMessage> observer = activeGrpcStreams.get(clusterId);
        if (observer == null) {
            return false;
        }
        try {
            synchronized (observer) {
                observer.onNext(message);
            }
            return true;
        } catch (Exception ex) {
            log.warn("Failed to send gRPC message to cluster {}: {}", clusterId, ex.getMessage());
            activeGrpcStreams.remove(clusterId, observer);
            return false;
        }
    }

    public void appendLog(UUID clusterId, String message) {
        List<String> logs = clusterLogs.computeIfAbsent(clusterId, k -> new CopyOnWriteArrayList<>());
        String line = "[" + Instant.now().toString() + "] " + message;
        logs.add(line);
        while (logs.size() > MAX_LOG_LINES) {
            logs.remove(0);
        }
    }

    public List<String> getLogs(UUID clusterId) {
        List<String> logs = clusterLogs.get(clusterId);
        if (logs == null) return Collections.emptyList();
        return new ArrayList<>(logs);
    }

    @Override
    public boolean dispatchTeardown(UUID clusterId) {
        if (!isConnected(clusterId)) return false;
        appendLog(clusterId, "Dispatching teardown command to remove bootstrapped resources...");
        if (activeGrpcStreams.containsKey(clusterId)) {
            return sendGrpcMessage(clusterId, ServerMessage.newBuilder()
                    .setTeardownCommand(TeardownCommand.newBuilder().setClusterId(clusterId.toString()).build())
                    .build());
        }
        return sendMessage(clusterId, Map.of(
                "type", "TEARDOWN_COMMAND",
                "clusterId", clusterId.toString()
        ));
    }

    public boolean sendMessage(UUID clusterId, Map<String, Object> payload) {
        WebSocketSession session = activeSessions.get(clusterId);
        if (session == null || !session.isOpen()) {
            log.warn("Cannot send message to cluster {}: no active WebSocket session", clusterId);
            return false;
        }
        try {
            String json = objectMapper.writeValueAsString(payload);
            synchronized (session) {
                session.sendMessage(new TextMessage(json));
            }
            return true;
        } catch (IOException ex) {
            log.error("Failed to send WebSocket message to cluster {}: {}", clusterId, ex.getMessage());
            return false;
        }
    }

    /**
     * Sends a Kubernetes API request through the agent WebSocket tunnel and waits for the response.
     * This allows a8s-cluster to call any K8s API on the remote cluster without direct port access.
     * Implements AgentProxyPort so Fabric8ClusterBootstrapAdapter can use it via the domain interface.
     */
    @Override
    public AgentProxyPort.K8sApiResponse sendApiRequest(UUID clusterId, String method, String path, String body, String contentType) {
        return sendApiRequest(clusterId, method, path, body, contentType, null);
    }

    @Override
    public AgentProxyPort.K8sApiResponse sendApiRequest(UUID clusterId, String method, String path, String body, String contentType, String cookie) {
        String requestId = clusterId + "-" + requestCounter.incrementAndGet();
        CompletableFuture<K8sApiResponse> future = new CompletableFuture<>();
        pendingRequests.put(requestId, future);

        boolean sent;
        if (activeGrpcStreams.containsKey(clusterId)) {
            K8sApiRequest.Builder reqBuilder = K8sApiRequest.newBuilder()
                    .setRequestId(requestId)
                    .setMethod(method)
                    .setPath(path);
            if (contentType != null && !contentType.isBlank()) {
                reqBuilder.setContentType(contentType);
            }
            if (body != null) {
                reqBuilder.setBody(body);
            }
            if (cookie != null && !cookie.isBlank()) {
                reqBuilder.setCookie(cookie);
            }
            sent = sendGrpcMessage(clusterId, ServerMessage.newBuilder().setK8SApiRequest(reqBuilder.build()).build());
        } else {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", "K8S_API_REQUEST");
            payload.put("requestId", requestId);
            payload.put("method", method);
            payload.put("path", path);
            if (contentType != null && !contentType.isBlank()) {
                payload.put("contentType", contentType);
            }
            if (body != null) payload.put("body", body);
            if (cookie != null && !cookie.isBlank()) payload.put("cookie", cookie);

            sent = sendMessage(clusterId, payload);
        }
        if (!sent) {
            pendingRequests.remove(requestId);
            return new AgentProxyPort.K8sApiResponse(503, "{\"message\":\"Agent not connected\"}");
        }

        try {
            K8sApiResponse r = future.get(PROXY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return new AgentProxyPort.K8sApiResponse(r.statusCode(), r.body(), r.rawBody(), r.contentType());
        } catch (TimeoutException ex) {
            log.warn("K8S_API_REQUEST timed out for cluster {} path={}", clusterId, path);
            return new AgentProxyPort.K8sApiResponse(504, "{\"message\":\"Agent proxy request timed out\"}");
        } catch (Exception ex) {
            log.error("K8S_API_REQUEST failed for cluster {}: {}", clusterId, ex.getMessage());
            return new AgentProxyPort.K8sApiResponse(500, "{\"message\":\"" + ex.getMessage() + "\"}");
        } finally {
            pendingRequests.remove(requestId);
        }
    }

    /**
     * Called by AgentWebSocketHandler when a K8S_API_RESPONSE arrives from the agent.
     */
    public void resolveApiResponse(String requestId, int statusCode, String body) {
        resolveApiResponse(requestId, statusCode, body, null, null);
    }

    public void resolveApiResponse(String requestId, int statusCode, String body, byte[] rawBody, String contentType) {
        CompletableFuture<K8sApiResponse> future = pendingRequests.remove(requestId);
        if (future != null) {
            byte[] effectiveRaw = (rawBody != null && rawBody.length > 0)
                    ? rawBody
                    : (body != null ? body.getBytes(java.nio.charset.StandardCharsets.UTF_8) : new byte[0]);
            future.complete(new K8sApiResponse(statusCode, body, effectiveRaw, contentType));
        } else {
            log.warn("Received K8S_API_RESPONSE for unknown requestId: {}", requestId);
        }
    }

    @Override
    public AgentProxyPort.HelmCommandResult executeHelmCommand(
            UUID clusterId,
            String action,
            String releaseName,
            String namespace,
            String repoName,
            String repoUrl,
            String chart,
            String version,
            String timeout
    ) {
        String requestId = clusterId + "-helm-" + requestCounter.incrementAndGet();
        CompletableFuture<AgentProxyPort.HelmCommandResult> future = new CompletableFuture<>();
        pendingHelmCommands.put(requestId, future);

        boolean sent;
        if (activeGrpcStreams.containsKey(clusterId)) {
            HelmCommand.Builder cmdBuilder = HelmCommand.newBuilder()
                    .setRequestId(requestId)
                    .setAction(action)
                    .setReleaseName(releaseName)
                    .setNamespace(namespace);
            if (repoName != null) cmdBuilder.setRepoName(repoName);
            if (repoUrl != null) cmdBuilder.setRepoUrl(repoUrl);
            if (chart != null) cmdBuilder.setChart(chart);
            if (version != null) cmdBuilder.setVersion(version);
            if (timeout != null) cmdBuilder.setTimeout(timeout);
            sent = sendGrpcMessage(clusterId, ServerMessage.newBuilder().setHelmCommand(cmdBuilder.build()).build());
        } else {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", "HELM_COMMAND");
            payload.put("requestId", requestId);
            payload.put("action", action);
            payload.put("releaseName", releaseName);
            payload.put("namespace", namespace);
            if (repoName != null) payload.put("repoName", repoName);
            if (repoUrl != null) payload.put("repoUrl", repoUrl);
            if (chart != null) payload.put("chart", chart);
            if (version != null) payload.put("version", version);
            if (timeout != null) payload.put("timeout", timeout);

            sent = sendMessage(clusterId, payload);
        }
        if (!sent) {
            pendingHelmCommands.remove(requestId);
            return new AgentProxyPort.HelmCommandResult(false, "Agent not connected");
        }

        try {
            return future.get(11, TimeUnit.MINUTES);
        } catch (TimeoutException ex) {
            log.warn("HELM_COMMAND timed out for cluster {} release={}", clusterId, releaseName);
            return new AgentProxyPort.HelmCommandResult(false, "Helm command timed out waiting for agent");
        } catch (Exception ex) {
            log.error("HELM_COMMAND failed for cluster {}: {}", clusterId, ex.getMessage());
            return new AgentProxyPort.HelmCommandResult(false, ex.getMessage());
        } finally {
            pendingHelmCommands.remove(requestId);
        }
    }

    public void resolveHelmCommandResult(String requestId, boolean success, String output) {
        CompletableFuture<AgentProxyPort.HelmCommandResult> future = pendingHelmCommands.remove(requestId);
        if (future != null) {
            future.complete(new AgentProxyPort.HelmCommandResult(success, output));
        } else {
            log.warn("Received HELM_COMMAND_RESULT for unknown requestId: {}", requestId);
        }
    }
}

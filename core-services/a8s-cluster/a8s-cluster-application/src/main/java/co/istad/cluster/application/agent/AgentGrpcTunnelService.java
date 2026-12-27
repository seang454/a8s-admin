package co.istad.cluster.application.agent;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.grpc.AgentHello;
import co.istad.cluster.grpc.AgentMessage;
import co.istad.cluster.grpc.AgentTunnelServiceGrpc;
import co.istad.cluster.grpc.BootstrapResult;
import co.istad.cluster.grpc.HelmCommandResult;
import co.istad.cluster.grpc.K8sApiResponse;
import co.istad.cluster.grpc.Pong;
import co.istad.cluster.grpc.ServerMessage;
import co.istad.cluster.service.ClusterApplicationServiceImpl;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * gRPC Bidirectional Streaming endpoint for in-cluster a8s-agent connections.
 * Replaces JSON-over-WebSocket with HTTP/2 multiplexed Protobuf streams.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AgentGrpcTunnelService extends AgentTunnelServiceGrpc.AgentTunnelServiceImplBase {

    private final GetClusterUseCase getClusterUseCase;
    private final ClusterApplicationServiceImpl clusterApplicationService;
    private final AgentSessionRegistry sessionRegistry;
    private final AgentWebSocketHandler agentWebSocketHandler;

    @Override
    public StreamObserver<AgentMessage> connect(StreamObserver<ServerMessage> responseObserver) {
        return new StreamObserver<>() {
            private UUID clusterId;

            @Override
            public void onNext(AgentMessage message) {
                switch (message.getPayloadCase()) {
                    case HELLO -> handleHello(message.getHello());
                    case PING -> {
                        if (clusterId != null) {
                            sessionRegistry.sendGrpcMessage(clusterId,
                                    ServerMessage.newBuilder().setPong(Pong.getDefaultInstance()).build());
                        }
                    }
                    case K8S_API_RESPONSE -> {
                        K8sApiResponse resp = message.getK8SApiResponse();
                        byte[] raw = resp.getRawBody().isEmpty() ? null : resp.getRawBody().toByteArray();
                        sessionRegistry.resolveApiResponse(
                                resp.getRequestId(), resp.getStatusCode(), resp.getBody(), raw, resp.getContentType()
                        );
                    }
                    case HELM_COMMAND_RESULT -> {
                        HelmCommandResult res = message.getHelmCommandResult();
                        sessionRegistry.resolveHelmCommandResult(res.getRequestId(), res.getSuccess(), res.getOutput());
                    }
                    case BOOTSTRAP_LOG -> {
                        if (clusterId != null) {
                            sessionRegistry.appendLog(clusterId, message.getBootstrapLog().getMessage());
                        }
                    }
                    case BOOTSTRAP_RESULT -> {
                        if (clusterId != null) {
                            BootstrapResult res = message.getBootstrapResult();
                            sessionRegistry.appendLog(clusterId, (res.getSuccess() ? "SUCCESS: " : "FAILED: ") + res.getMessage());
                            clusterApplicationService.completeAgentBootstrap(clusterId, res.getSuccess());
                        }
                    }
                    case TEARDOWN_RESULT -> {
                        if (clusterId != null) {
                            log.info("Agent teardown result for cluster {}: {}", clusterId, message.getTeardownResult().getSuccess());
                        }
                    }
                    case EXEC_OUTPUT -> {
                        var out = message.getExecOutput();
                        sessionRegistry.handleExecOutput(
                                out.getSessionId(), out.getData().toByteArray(), out.getClosed(), out.getError());
                    }
                    case PAYLOAD_NOT_SET -> log.debug("Received empty gRPC AgentMessage");
                }
            }

            private void handleHello(AgentHello hello) {
                String token = hello.getToken();
                if (token == null || token.isBlank()) {
                    log.warn("Rejected agent gRPC stream: missing token");
                    responseObserver.onError(Status.UNAUTHENTICATED.withDescription("Missing agent token").asRuntimeException());
                    return;
                }

                Optional<ClusterAggregate> clusterOpt = getClusterUseCase.getClusterByAgentToken(token);
                if (clusterOpt.isEmpty()) {
                    log.warn("Rejected agent gRPC stream: invalid token");
                    responseObserver.onError(Status.PERMISSION_DENIED.withDescription("Invalid agent token").asRuntimeException());
                    return;
                }

                ClusterAggregate cluster = clusterOpt.get();
                this.clusterId = cluster.getId();
                sessionRegistry.registerGrpcStream(clusterId, responseObserver);
                String remoteIp = AgentGrpcServerLifecycle.CLIENT_IP_CTX_KEY.get();
                if (remoteIp != null && !remoteIp.isBlank()) {
                    sessionRegistry.setAgentRemoteIp(clusterId, remoteIp);
                }

                log.info("Agent gRPC stream authenticated for cluster '{}' ({}) [k8s={}, ip={}]",
                        cluster.getName(), clusterId, hello.getK8SVersion(), remoteIp != null ? remoteIp : "unknown");

                String apiEndpoint = hello.getApiServerEndpoint().isBlank()
                        ? "https://kubernetes.default.svc"
                        : hello.getApiServerEndpoint();
                if (cluster.getStatus() == ClusterStatus.PENDING || cluster.getStatus() == ClusterStatus.DISCONNECTED) {
                    clusterApplicationService.markAgentClusterConnected(clusterId, apiEndpoint);
                }
                sessionRegistry.appendLog(clusterId, "gRPC Handshake OK (Kubernetes " + hello.getK8SVersion() + ").");

                // Zero-touch auto-bootstrap for provisioned clusters (K3S/GCP/AWS/etc.) and SELL clusters
                boolean isProvisionedOrSell = cluster.getProvider() != co.istad.cluster.domain.enums.ClusterProvider.BYOK
                        || "SELL".equalsIgnoreCase(cluster.getPlanTierTag());
                boolean needsBootstrap = cluster.getStatus() != ClusterStatus.ACTIVE
                        && cluster.getStatus() != ClusterStatus.BOOTSTRAPPING
                        && cluster.getStatus() != ClusterStatus.DELETING
                        && cluster.getStatus() != ClusterStatus.CLEANUP_FAILED;
                if (isProvisionedOrSell && needsBootstrap) {
                    sessionRegistry.appendLog(clusterId, "Auto-bootstrap triggered via gRPC handshake...");
                    agentWebSocketHandler.triggerBootstrap(clusterId);
                }
            }

            @Override
            public void onError(Throwable t) {
                if (clusterId != null) {
                    sessionRegistry.removeGrpcStream(clusterId, responseObserver);
                    sessionRegistry.appendLog(clusterId, "Agent gRPC stream error: " + t.getMessage());
                    log.warn("Agent gRPC stream error for cluster {}: {}", clusterId, t.getMessage());
                }
            }

            @Override
            public void onCompleted() {
                if (clusterId != null) {
                    sessionRegistry.removeGrpcStream(clusterId, responseObserver);
                    sessionRegistry.appendLog(clusterId, "Agent gRPC stream closed");
                    log.info("Agent gRPC stream closed for cluster {}", clusterId);
                }
                try {
                    responseObserver.onCompleted();
                } catch (Exception ignored) {}
            }
        };
    }
}

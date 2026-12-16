package co.istad.cluster.application.agent;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import javax.net.ssl.KeyManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;

/**
 * Embedded gRPC Netty server lifecycle for in-cluster a8s-agent bidirectional streaming.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AgentGrpcServerLifecycle {

    private static final int MAX_MESSAGE_SIZE_BYTES = 16 * 1024 * 1024; // 16 MB
    public static final Context.Key<String> CLIENT_IP_CTX_KEY = Context.key("a8s-agent-client-ip");
    private static final Metadata.Key<String> CF_CONNECTING_IP =
            Metadata.Key.of("cf-connecting-ip", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> X_FORWARDED_FOR =
            Metadata.Key.of("x-forwarded-for", Metadata.ASCII_STRING_MARSHALLER);

    private final AgentGrpcTunnelService agentGrpcTunnelService;

    @Value("${a8s.agent.grpc-port:9091}")
    private int grpcPort;

    @Value("${a8s.agent.grpc-server-tls:true}")
    private boolean grpcServerTls;

    private Server server;

    @PostConstruct
    public void start() throws Exception {
        ServerInterceptor clientIpInterceptor = new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                    ServerCall<ReqT, RespT> call,
                    Metadata headers,
                    ServerCallHandler<ReqT, RespT> next
            ) {
                String ip = headers.get(CF_CONNECTING_IP);
                if (ip == null || ip.isBlank()) {
                    String xff = headers.get(X_FORWARDED_FOR);
                    if (xff != null && !xff.isBlank()) {
                        ip = xff.split(",")[0].trim();
                    }
                }
                if (ip == null || ip.isBlank()) {
                    Object remoteAddr = call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR);
                    if (remoteAddr instanceof java.net.InetSocketAddress isa && isa.getAddress() != null) {
                        ip = isa.getAddress().getHostAddress();
                    }
                }
                Context ctx = ip != null && !ip.isBlank()
                        ? Context.current().withValue(CLIENT_IP_CTX_KEY, ip.trim())
                        : Context.current();
                return Contexts.interceptCall(ctx, call, headers, next);
            }
        };

        NettyServerBuilder builder = NettyServerBuilder.forPort(grpcPort)
                .intercept(clientIpInterceptor)
                .addService(agentGrpcTunnelService)
                .maxInboundMessageSize(MAX_MESSAGE_SIZE_BYTES)
                .permitKeepAliveWithoutCalls(true)
                .permitKeepAliveTime(15, TimeUnit.SECONDS);

        if (grpcServerTls) {
            ClassPathResource keystoreResource = new ClassPathResource("grpc-tls.p12");
            if (keystoreResource.exists()) {
                char[] password = "changeit".toCharArray();
                KeyStore keyStore = KeyStore.getInstance("PKCS12");
                try (InputStream is = keystoreResource.getInputStream()) {
                    keyStore.load(is, password);
                }
                KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(keyStore, password);
                SslContext sslContext = GrpcSslContexts.configure(
                        SslContextBuilder.forServer(kmf), SslProvider.JDK
                ).build();
                builder.sslContext(sslContext);
                log.info("Enabled TLS (ALPN h2) on a8s-cluster gRPC server");
            }
        }

        server = builder.build().start();
        log.info("a8s-cluster gRPC Agent Tunnel server started on port {} (tls={})", grpcPort, grpcServerTls);
    }

    @PreDestroy
    public void stop() {
        if (server != null) {
            log.info("Shutting down a8s-cluster gRPC Agent Tunnel server...");
            server.shutdown();
            try {
                if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                server.shutdownNow();
            }
        }
    }
}

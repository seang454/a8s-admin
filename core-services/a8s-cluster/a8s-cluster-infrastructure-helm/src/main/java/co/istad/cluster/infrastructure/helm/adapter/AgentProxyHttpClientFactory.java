package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.service.port.output.AgentProxyPort;
import io.fabric8.kubernetes.client.http.AsyncBody;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;
import io.fabric8.kubernetes.client.http.Interceptor;
import io.fabric8.kubernetes.client.http.StandardHttpRequest;
import io.fabric8.kubernetes.client.http.TlsVersion;
import io.fabric8.kubernetes.client.http.WebSocket;
import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.KeyManager;
import javax.net.ssl.TrustManager;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Custom Fabric8 HttpClient factory that routes all Kubernetes API calls
 * through the a8s-agent WebSocket tunnel instead of making direct HTTPS calls.
 *
 * <p>IMPORTANT: We do NOT extend StandardHttpClientBuilder because its constructor
 * requires a non-null parent factory and touches native resources on initialization,
 * causing a Windows JVM crash (exit 0xC0000005 ACCESS_VIOLATION) when null is passed.</p>
 */
@Slf4j
public class AgentProxyHttpClientFactory implements HttpClient.Factory {

    private final UUID clusterId;
    private final AgentProxyPort agentProxyPort;

    public AgentProxyHttpClientFactory(UUID clusterId, AgentProxyPort agentProxyPort) {
        this.clusterId = clusterId;
        this.agentProxyPort = agentProxyPort;
    }

    @Override
    public HttpClient.Builder newBuilder() {
        return new AgentProxyHttpClientBuilder(clusterId, agentProxyPort);
    }

    @Override
    public int priority() {
        return Integer.MAX_VALUE;
    }

    // ─── Builder (implements HttpClient.Builder directly — no StandardHttpClientBuilder) ──

    static final class AgentProxyHttpClientBuilder implements HttpClient.Builder {

        private final UUID clusterId;
        private final AgentProxyPort agentProxyPort;

        AgentProxyHttpClientBuilder(UUID clusterId, AgentProxyPort agentProxyPort) {
            this.clusterId = clusterId;
            this.agentProxyPort = agentProxyPort;
        }

        @Override
        public HttpClient build() {
            return new AgentProxyHttpClient(clusterId, agentProxyPort);
        }

        // ── HttpClient.Builder abstract methods ──────────────────────────────────

        @Override
        public HttpClient.Builder connectTimeout(long timeout, TimeUnit unit) { return this; }

        @Override
        public HttpClient.Builder addOrReplaceInterceptor(String name, Interceptor interceptor) { return this; }

        @Override
        public HttpClient.Builder authenticatorNone() { return this; }

        @Override
        public HttpClient.Builder sslContext(KeyManager[] keyManagers, TrustManager[] trustManagers) { return this; }

        @Override
        public HttpClient.Builder followAllRedirects() { return this; }

        @Override
        public HttpClient.Builder proxyAddress(InetSocketAddress proxyAddress) { return this; }

        @Override
        public HttpClient.Builder proxyAuthorization(String credentials) { return this; }

        @Override
        public HttpClient.Builder tlsVersions(TlsVersion... tlsVersions) { return this; }

        @Override
        public HttpClient.Builder preferHttp11() { return this; }

        @Override
        public HttpClient.Builder proxyType(HttpClient.ProxyType proxyType) { return this; }

        // ── DerivedClientBuilder abstract methods ────────────────────────────────

        @Override
        public HttpClient.DerivedClientBuilder tag(Object tag) { return this; }
    }

    // ─── Client ─────────────────────────────────────────────────────────────────

    static final class AgentProxyHttpClient implements HttpClient {

        private final UUID clusterId;
        private final AgentProxyPort agentProxyPort;
        private volatile boolean closed = false;

        AgentProxyHttpClient(UUID clusterId, AgentProxyPort agentProxyPort) {
            this.clusterId = clusterId;
            this.agentProxyPort = agentProxyPort;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public DerivedClientBuilder newBuilder() {
            return new AgentProxyHttpClientBuilder(clusterId, agentProxyPort);
        }

        @Override
        public WebSocket.Builder newWebSocketBuilder() {
            throw new UnsupportedOperationException("WebSocket is not supported over agent proxy");
        }

        @Override
        public HttpRequest.Builder newHttpRequestBuilder() {
            return new StandardHttpRequest.Builder();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, Class<T> type) {
            return CompletableFuture.supplyAsync(() -> {
                AgentProxyPort.K8sApiResponse response = executeOverTunnel(request);
                byte[] responseBytes = toBytes(response.body());
                return buildResponse(request, response.statusCode(), responseBytes, type);
            });
        }

        @Override
        public CompletableFuture<HttpResponse<AsyncBody>> consumeBytes(
                HttpRequest request,
                AsyncBody.Consumer<List<ByteBuffer>> consumer
        ) {
            return CompletableFuture.supplyAsync(() -> {
                AgentProxyPort.K8sApiResponse response = executeOverTunnel(request);
                byte[] responseBytes = toBytes(response.body());
                CompletableFuture<Void> doneFuture = new CompletableFuture<>();
                AsyncBody asyncBody = new AsyncBody() {
                    @Override
                    public void consume() {
                        try {
                            if (responseBytes.length > 0) {
                                consumer.consume(List.of(ByteBuffer.wrap(responseBytes)), this);
                            }
                            doneFuture.complete(null);
                        } catch (Exception ex) {
                            doneFuture.completeExceptionally(ex);
                        }
                    }

                    @Override
                    public CompletableFuture<Void> done() {
                        return doneFuture;
                    }

                    @Override
                    public void cancel() {
                        doneFuture.cancel(true);
                    }
                };
                return buildResponse(request, response.statusCode(), asyncBody);
            });
        }

        // ── Tunnel dispatch ──────────────────────────────────────────────────────

        private AgentProxyPort.K8sApiResponse executeOverTunnel(HttpRequest request) {
            String path = request.uri().getRawPath();
            if (request.uri().getRawQuery() != null) {
                path = path + "?" + request.uri().getRawQuery();
            }
            String method = request.method();
            String body = request.bodyString();

            String contentType = null;
            if (request instanceof StandardHttpRequest stdReq
                    && stdReq.getContentType() != null
                    && !stdReq.getContentType().isBlank()) {
                contentType = stdReq.getContentType();
            } else {
                List<String> contentTypes = request.headers("Content-Type");
                if (contentTypes != null && !contentTypes.isEmpty()) {
                    contentType = contentTypes.get(0);
                }
            }
            if (contentType == null || contentType.isBlank()) {
                contentType = "application/json";
            }

            log.debug("Agent proxy K8S call: {} {} ({})", method, path, contentType);
            AgentProxyPort.K8sApiResponse response = agentProxyPort.sendApiRequest(clusterId, method, path, body, contentType);
            // Reading again is always safe, and one hiccup must not fail a job made of many reads. The regular
            // Kubernetes client does this too. 504 is left out: that request already waited two minutes.
            for (long pause : RETRY_PAUSES_MS) {
                if (!"GET".equals(method) || !isTemporary(response.statusCode())) break;
                log.debug("Agent proxy K8S call: {} answered {}, trying again", path, response.statusCode());
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                }
                response = agentProxyPort.sendApiRequest(clusterId, method, path, body, contentType);
            }
            return response;
        }

        private static final long[] RETRY_PAUSES_MS = {500, 1500};

        private static boolean isTemporary(int status) {
            return status == 429 || status == 500 || status == 502 || status == 503;
        }

        // ── Helpers ─────────────────────────────────────────────────────────────

        private static byte[] toBytes(String body) {
            return body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        }

        @SuppressWarnings("unchecked")
        private <T> HttpResponse<T> buildResponse(HttpRequest request, int statusCode, byte[] body, Class<T> type) {
            T typedBody;
            if (type == byte[].class) {
                typedBody = (T) body;
            } else if (type == InputStream.class) {
                typedBody = (T) new ByteArrayInputStream(body);
            } else {
                typedBody = (T) new String(body, StandardCharsets.UTF_8);
            }
            return buildResponse(request, statusCode, typedBody);
        }

        private <T> HttpResponse<T> buildResponse(HttpRequest request, int statusCode, T body) {
            Map<String, List<String>> headers = Map.of("Content-Type", List.of("application/json"));
            return new HttpResponse<>() {
                @Override public int code() { return statusCode; }
                @Override public T body() { return body; }
                @Override public List<String> headers(String key) { return headers.getOrDefault(key, Collections.emptyList()); }
                @Override public Map<String, List<String>> headers() { return headers; }
                @Override public HttpRequest request() { return request; }
                @Override public Optional<HttpResponse<?>> previousResponse() { return Optional.empty(); }
            };
        }
    }
}

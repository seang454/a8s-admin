package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.infrastructure.helm.config.ArgoCdProperties;
import co.istad.cluster.service.port.output.ArgoCdClusterRegistrationPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import javax.net.ssl.*;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@Slf4j
public class ArgoCdClusterRegistrationAdapter implements ArgoCdClusterRegistrationPort {

    private final ArgoCdProperties properties;
    private final RestTemplate restTemplate;

    public ArgoCdClusterRegistrationAdapter(ArgoCdProperties properties) {
        this.properties = properties;
        this.restTemplate = createRestTemplate(properties.isBypassSslVerification());
    }

    @Override
    public void registerClusterInArgoCd(ClusterAggregate cluster) {
        if (!properties.isEnabled() || !StringUtils.hasText(cluster.getApiServerEndpoint())) {
            log.info("ArgoCD integration disabled or empty cluster API endpoint. Skipping registration for cluster: {}", cluster.getName());
            return;
        }
        // Agent-mode clusters (Option 2 hub-and-spoke) connect via argocd-agent-principal and
        // are registered on the Central Hub via Secret argocd/cluster-<uuid> during Stage 2.
        // Skipping legacy REST registration avoids creating a duplicate https://kubernetes.default.svc entry.
        if (!StringUtils.hasText(cluster.getKubeconfigEncrypted())
                || cluster.getApiServerEndpoint().contains("kubernetes.default.svc")) {
            log.info("Skipping legacy Argo CD REST cluster registration for agent-mode cluster '{}' (managed by argocd-agent hub Secret cluster-{}).",
                    cluster.getName(), cluster.getId());
            return;
        }

        try {
            String url = properties.getServerUrl().replaceAll("/+$", "") + "/api/v1/clusters";

            Map<String, Object> tlsClientConfig = new LinkedHashMap<>();
            tlsClientConfig.put("insecure", true);

            Map<String, Object> config = new LinkedHashMap<>();
            config.put("tlsClientConfig", tlsClientConfig);
            if (StringUtils.hasText(cluster.getKubeconfigEncrypted())) {
                config.put("bearerToken", cluster.getKubeconfigEncrypted());
            }

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("name", cluster.getName());
            payload.put("server", cluster.getApiServerEndpoint());
            payload.put("config", config);
            payload.put("namespaces", List.of("*"));

            HttpHeaders headers = buildHeaders();
            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);

            log.info("Registering cluster '{}' ({}) with central Argo CD at {}", cluster.getName(), cluster.getApiServerEndpoint(), url);
            ResponseEntity<String> response = restTemplate.postForEntity(url, entity, String.class);
            log.info("Argo CD cluster registration response status: {}", response.getStatusCode());
        } catch (Exception ex) {
            log.warn("Could not register cluster in Argo CD via REST API ({}) - credentials may be applied via K8s Secret directly.", ex.getMessage());
        }
    }

    @Override
    public void unregisterClusterFromArgoCd(ClusterAggregate cluster) {
        if (!properties.isEnabled() || !StringUtils.hasText(cluster.getApiServerEndpoint())) {
            return;
        }
        // Agent clusters were never registered here. Their address is "kubernetes.default.svc", which to the
        // central Argo CD means itself, so this call would remove the hub's own cluster.
        if (!StringUtils.hasText(cluster.getKubeconfigEncrypted())
                || cluster.getApiServerEndpoint().contains("kubernetes.default.svc")) {
            return;
        }

        try {
            String url = properties.getServerUrl().replaceAll("/+$", "") + "/api/v1/clusters/" + cluster.getApiServerEndpoint();
            HttpHeaders headers = buildHeaders();
            HttpEntity<Void> entity = new HttpEntity<>(headers);

            log.info("Unregistering cluster '{}' from Argo CD", cluster.getName());
            restTemplate.exchange(url, HttpMethod.DELETE, entity, Void.class);
        } catch (Exception ex) {
            log.warn("Failed to unregister cluster from Argo CD: {}", ex.getMessage());
        }
    }

    private HttpHeaders buildHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(Collections.singletonList(MediaType.APPLICATION_JSON));
        if (StringUtils.hasText(properties.getToken())) {
            headers.setBearerAuth(properties.getToken());
        }
        return headers;
    }

    private RestTemplate createRestTemplate(boolean bypassSsl) {
        if (!bypassSsl) {
            return new RestTemplate();
        }
        try {
            TrustManager[] trustAllCerts = new TrustManager[]{
                    new X509TrustManager() {
                        public X509Certificate[] getAcceptedIssuers() { return null; }
                        public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                        public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                    }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAllCerts, new java.security.SecureRandom());

            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
                @Override
                protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                    if (connection instanceof HttpsURLConnection) {
                        ((HttpsURLConnection) connection).setSSLSocketFactory(sc.getSocketFactory());
                        ((HttpsURLConnection) connection).setHostnameVerifier((hostname, session) -> true);
                    }
                    super.prepareConnection(connection, httpMethod);
                }
            };
            return new RestTemplate(factory);
        } catch (Exception e) {
            log.error("Failed to create SSL-bypassing RestTemplate for ArgoCD client", e);
            return new RestTemplate();
        }
    }
}

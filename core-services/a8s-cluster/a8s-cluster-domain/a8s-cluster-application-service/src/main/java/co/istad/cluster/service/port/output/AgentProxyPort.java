package co.istad.cluster.service.port.output;

import java.util.UUID;

/**
 * Output port for proxying Kubernetes API calls through the in-cluster a8s-agent WebSocket tunnel.
 * This allows a8s-cluster to control remote clusters that have no public port 6443 exposed.
 */
public interface AgentProxyPort {

    record K8sApiResponse(int statusCode, String body, byte[] rawBody, String contentType) {
        public K8sApiResponse(int statusCode, String body) {
            this(statusCode, body, body != null ? body.getBytes(java.nio.charset.StandardCharsets.UTF_8) : new byte[0], null);
        }
    }

    record HelmCommandResult(boolean success, String output) {}

    /**
     * Returns true if the agent for the given cluster is currently connected.
     */
    boolean isAgentConnected(UUID clusterId);

    /**
     * Returns the detected public remote IP of the connected agent (e.g. from cf-connecting-ip / x-forwarded-for / socket), if known.
     */
    default String getAgentRemoteIp(UUID clusterId) {
        return null;
    }

    /**
     * Sends a Kubernetes API request through the agent WebSocket tunnel and returns the response.
     * Blocks until response arrives or times out.
     */
    K8sApiResponse sendApiRequest(UUID clusterId, String method, String path, String body, String contentType);

    /**
     * Sends a Kubernetes API request with an optional Cookie header (used for Argo CD UI proxying).
     */
    default K8sApiResponse sendApiRequest(UUID clusterId, String method, String path, String body, String contentType, String cookie) {
        return sendApiRequest(clusterId, method, path, body, contentType);
    }

    /**
     * Executes a Helm INSTALL/UNINSTALL command locally inside the cluster via the connected a8s-agent.
     */
    HelmCommandResult executeHelmCommand(
            UUID clusterId,
            String action,
            String releaseName,
            String namespace,
            String repoName,
            String repoUrl,
            String chart,
            String version,
            String timeout
    );
}

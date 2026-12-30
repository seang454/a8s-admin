package co.istad.a8scommonsecurity.util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Verifies that a workspaceId belongs to the authenticated caller's JWT.
 * - ADMIN / SUPER_ADMIN: always allowed.
 * - Fast path: if callerUserId == workspaceId, allowed immediately.
 * - Multi-workspace path: verifies via workspace-query-service using the caller's own Bearer JWT
 *   (cached briefly per (callerUserId, workspaceId)).
 */
public class WorkspaceOwnershipGuard {

    private static final long ALLOW_CACHE_TTL_SECONDS = 60;
    private static final long DENY_CACHE_TTL_SECONDS = 15;

    private final String gatewayBaseUrl;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    private record CacheEntry(boolean allowed, Instant expiresAt) {}

    public WorkspaceOwnershipGuard(
            @Value("${a8s.security.workspace-verify-base-url:http://localhost:9999}") String gatewayBaseUrl
    ) {
        this.gatewayBaseUrl = gatewayBaseUrl != null ? gatewayBaseUrl.replaceAll("/+$", "") : "http://localhost:9999";
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    public boolean canAccessWorkspace(UUID workspaceId, Authentication authentication) {
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return true;
        }
        if (workspaceId == null) {
            return false;
        }
        UUID callerUserId = TenantSecurityUtils.resolveCallerUserId(authentication);
        if (callerUserId == null) {
            return false;
        }
        if (callerUserId.equals(workspaceId)) {
            return true;
        }

        String cacheKey = callerUserId + ":" + workspaceId;
        CacheEntry cached = cache.get(cacheKey);
        Instant now = Instant.now();
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.allowed();
        }

        String tokenValue = extractBearerToken(authentication);
        if (tokenValue == null || tokenValue.isBlank()) {
            return false;
        }

        boolean allowed = verifyViaWorkspaceQuery(workspaceId, tokenValue);
        cache.put(cacheKey, new CacheEntry(
                allowed,
                now.plusSeconds(allowed ? ALLOW_CACHE_TTL_SECONDS : DENY_CACHE_TTL_SECONDS)
        ));
        return allowed;
    }

    public boolean canAccessProject(UUID projectId, Authentication authentication) {
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return true;
        }
        if (projectId == null) {
            return false;
        }
        UUID callerUserId = TenantSecurityUtils.resolveCallerUserId(authentication);
        if (callerUserId == null) {
            return false;
        }

        String cacheKey = "proj:" + callerUserId + ":" + projectId;
        CacheEntry cached = cache.get(cacheKey);
        Instant now = Instant.now();
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.allowed();
        }

        String tokenValue = extractBearerToken(authentication);
        if (tokenValue == null || tokenValue.isBlank()) {
            return false;
        }

        boolean allowed = verifyViaEndpoint("/api/v1/projects/" + projectId, tokenValue);
        cache.put(cacheKey, new CacheEntry(
                allowed,
                now.plusSeconds(allowed ? ALLOW_CACHE_TTL_SECONDS : DENY_CACHE_TTL_SECONDS)
        ));
        return allowed;
    }

    /** True when this is the namespace, or the id, of a workspace the caller owns or has joined. */
    public boolean canAccessNamespace(String namespace, Authentication authentication) {
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return true;
        }
        UUID callerUserId = TenantSecurityUtils.resolveCallerUserId(authentication);
        String tokenValue = extractBearerToken(authentication);
        if (namespace == null || namespace.isBlank() || callerUserId == null || tokenValue == null || tokenValue.isBlank()) {
            return false;
        }

        String cacheKey = "ns:" + callerUserId + ":" + namespace;
        CacheEntry cached = cache.get(cacheKey);
        Instant now = Instant.now();
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.allowed();
        }
        boolean allowed = callerHasNamespace(namespace, tokenValue);
        cache.put(cacheKey, new CacheEntry(
                allowed,
                now.plusSeconds(allowed ? ALLOW_CACHE_TTL_SECONDS : DENY_CACHE_TTL_SECONDS)
        ));
        return allowed;
    }

    /**
     * Why the caller may not deploy, or empty when they may. Every service that can start a deployment
     * must ask, not only the first one: they are all reachable through the gateway.
     *
     * @param workspace     namespace or id of the workspace deployed into
     * @param targetCluster the chosen cluster, or blank for the platform's default
     */
    public Optional<String> findDeploymentRefusal(String workspace, String targetCluster, Authentication authentication) {
        if (!canAccessNamespace(workspace, authentication)) {
            return Optional.of("You do not have access to this workspace.");
        }
        if (targetCluster != null && !targetCluster.isBlank() && !canUseCluster(targetCluster, authentication)) {
            return Optional.of("You cannot deploy to this cluster. Choose one of your own clusters or a shared one.");
        }
        return Optional.empty();
    }

    /**
     * True when the caller may deploy to the cluster: their own, or a shared one offered to their plan.
     * This is exactly the list the cluster service shows them when they choose a cluster.
     *
     * @param targetCluster a cluster id, with or without the "cluster-" prefix of its agent name
     */
    public boolean canUseCluster(String targetCluster, Authentication authentication) {
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return true;
        }
        UUID callerUserId = TenantSecurityUtils.resolveCallerUserId(authentication);
        String tokenValue = extractBearerToken(authentication);
        String clusterId = targetCluster == null ? "" : targetCluster.trim().toLowerCase(Locale.ROOT).replaceFirst("^cluster-", "");
        if (clusterId.isEmpty() || callerUserId == null || tokenValue == null || tokenValue.isBlank()) {
            return false;
        }

        String cacheKey = "cluster:" + callerUserId + ":" + clusterId;
        CacheEntry cached = cache.get(cacheKey);
        Instant now = Instant.now();
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.allowed();
        }
        boolean allowed = false;
        for (JsonNode cluster : fetchList("/api/v1/clusters?includeManaged=true", tokenValue)) {
            if (clusterId.equals(cluster.path("id").asText())) {
                allowed = !"DELETING".equals(cluster.path("status").asText()); // its tools are being removed
                break;
            }
        }
        cache.put(cacheKey, new CacheEntry(
                allowed,
                now.plusSeconds(allowed ? ALLOW_CACHE_TTL_SECONDS : DENY_CACHE_TTL_SECONDS)
        ));
        return allowed;
    }

    /**
     * The shared cluster for callers who did not choose one of their own, as its agent name. Empty when none of
     * those offered to their plan is running.
     */
    public Optional<String> findSharedCluster(Authentication authentication) {
        String tokenValue = extractBearerToken(authentication);
        if (tokenValue == null || tokenValue.isBlank()) {
            return Optional.empty();
        }
        for (JsonNode cluster : fetchList("/api/v1/clusters?includeManaged=true", tokenValue)) {
            String status = cluster.path("status").asText();
            // SELL: kept for one customer who buys it. Administrators see those as well.
            if ("MANAGED".equalsIgnoreCase(cluster.path("ownershipType").asText())
                    && !"SELL".equalsIgnoreCase(cluster.path("planTierTag").asText())
                    && ("ACTIVE".equals(status) || "CONNECTED".equals(status))) {
                return Optional.of("cluster-" + cluster.path("id").asText());
            }
        }
        return Optional.empty();
    }

    /** True only for the caller's own clusters. A shared one can be deployed to, but it is not theirs to change. */
    public boolean ownsCluster(String clusterId, Authentication authentication) {
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return true;
        }
        UUID callerUserId = TenantSecurityUtils.resolveCallerUserId(authentication);
        String tokenValue = extractBearerToken(authentication);
        if (clusterId == null || clusterId.isBlank() || callerUserId == null || tokenValue == null || tokenValue.isBlank()) {
            return false;
        }
        String wanted = clusterId.trim().toLowerCase(Locale.ROOT);
        for (JsonNode cluster : fetchList("/api/v1/clusters", tokenValue)) {
            if (wanted.equals(cluster.path("id").asText()) && !"MANAGED".equalsIgnoreCase(cluster.path("ownershipType").asText())) {
                return true;
            }
        }
        return false;
    }

    /** The namespace of one of the caller's workspaces. */
    public Optional<String> findNamespace(UUID workspaceId, Authentication authentication) {
        String tokenValue = extractBearerToken(authentication);
        if (workspaceId == null || tokenValue == null || tokenValue.isBlank()) {
            return Optional.empty();
        }
        for (JsonNode workspace : fetchCallerWorkspaces(tokenValue)) {
            String namespace = workspace.path("namespace").asText("");
            if (workspaceId.toString().equals(workspace.path("id").asText()) && !namespace.isBlank()) {
                return Optional.of(namespace);
            }
        }
        return Optional.empty();
    }

    private boolean callerHasNamespace(String namespace, String bearerToken) {
        for (JsonNode workspace : fetchCallerWorkspaces(bearerToken)) {
            // A workspace without a namespace deploys into one named after its id.
            if (namespace.equals(workspace.path("namespace").asText()) || namespace.equals(workspace.path("id").asText())) {
                return true;
            }
        }
        return false;
    }

    /** Workspaces the caller owns or has joined. */
    private JsonNode fetchCallerWorkspaces(String bearerToken) {
        return fetchList("/api/v1/workspaces/me", bearerToken);
    }

    /** Empty when the list cannot be read, which callers treat as "no access". */
    private JsonNode fetchList(String path, String bearerToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(gatewayBaseUrl + path))
                    .timeout(Duration.ofSeconds(4))
                    .header("Authorization", "Bearer " + bearerToken)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                return objectMapper.readTree(response.body());
            }
        } catch (Exception ignored) {
            // Falls through to the empty list.
        }
        return objectMapper.createArrayNode();
    }

    private boolean verifyViaWorkspaceQuery(UUID workspaceId, String bearerToken) {
        return verifyViaEndpoint("/api/v1/workspaces/" + workspaceId, bearerToken);
    }

    private boolean verifyViaEndpoint(String path, String bearerToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(gatewayBaseUrl + path))
                    .timeout(Duration.ofSeconds(4))
                    .header("Authorization", "Bearer " + bearerToken)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception ignored) {
            return false;
        }
    }

    private String extractBearerToken(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            return jwt.getTokenValue();
        }
        return null;
    }
}

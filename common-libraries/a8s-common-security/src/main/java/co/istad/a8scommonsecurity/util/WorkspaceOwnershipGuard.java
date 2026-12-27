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

    /** True when the namespace belongs to a workspace the caller owns or has joined. */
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
            if (namespace.equals(workspace.path("namespace").asText())) {
                return true;
            }
        }
        return false;
    }

    /** Workspaces the caller owns or has joined; empty when they cannot be read. */
    private JsonNode fetchCallerWorkspaces(String bearerToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(gatewayBaseUrl + "/api/v1/workspaces/me"))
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
            // Treated as "no access".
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

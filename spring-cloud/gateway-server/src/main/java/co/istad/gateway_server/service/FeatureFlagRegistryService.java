package co.istad.gateway_server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.client.discovery.ReactiveDiscoveryClient;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.AntPathMatcher;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
@Slf4j
public class FeatureFlagRegistryService {

    private static final String REDIS_KEY_PREFIX = "a8s:feature-flags:";

    private final ReactiveDiscoveryClient discoveryClient;
    private final ReactiveRedisTemplate<String, String> redisTemplate;
    private final ObjectMapper objectMapper;

    private final AntPathMatcher pathMatcher = new AntPathMatcher();
    private final Map<String, FlagState> flagStates = new ConcurrentHashMap<>();

    public record ModuleDefinition(
            String key,
            String label,
            String description,
            String serviceId,
            List<String> routePatterns
    ) {}

    public record FlagState(
            boolean enabled,
            String reason,
            String updatedAt
    ) {}

    public record CapabilityStatus(
            String key,
            String label,
            String description,
            String serviceId,
            boolean enabled,
            boolean healthy,
            boolean available,
            int instanceCount,
            String reason,
            String updatedAt
    ) {}

    private static final List<ModuleDefinition> MODULES = List.of(
            new ModuleDefinition(
                    "billing",
                    "Billing & Upgrade",
                    "Subscriptions, quotas, invoices, and plan upgrades",
                    "billing-service",
                    List.of(
                            "/api/v1/billing/**",
                            "/api/v1/subscriptions/**",
                            "/api/v1/invoices/**",
                            "/api/v1/payments/**",
                            "/api/v1/workspaces/entitlements",
                            "/api/v1/workspaces/quota-pricing",
                            "/api/v1/workspaces/quota-requests",
                            "/api/v1/workspaces/quota-requests/**"
                    )
            ),
            new ModuleDefinition(
                    "codeQuality",
                    "Code Quality",
                    "Real-time static code analysis, issues, and quality gates",
                    "security-scanner",
                    List.of(
                            "/api/v1/projects/*/code-quality",
                            "/api/v1/projects/*/code-quality/**",
                            "/api/v1/projects/*/sonarqube",
                            "/api/v1/projects/*/sonarqube/**"
                    )
            ),
            new ModuleDefinition(
                    "securityScanner",
                    "Security Scanner",
                    "Container vulnerability scanning and security reports",
                    "security-scanner",
                    List.of(
                            "/api/v1/security-scans/**",
                            "/api/v1/image-scanner/**",
                            "/api/v1/security/**"
                    )
            ),
            new ModuleDefinition(
                    "aiCopilot",
                    "AI Copilot",
                    "AI-assisted architecture, deployment, and troubleshooting",
                    "ai-copilot-service",
                    List.of(
                            "/api/v1/ai-conversations/**",
                            "/api/v1/ai/**"
                    )
            ),
            new ModuleDefinition(
                    "monitoring",
                    "Monitoring & Alerts",
                    "Live telemetry metrics, alerts, and runtime analytics",
                    "monitoring-metrics-service",
                    List.of(
                            "/api/v1/alert-rules/**",
                            "/api/v1/alerts/**",
                            "/api/v1/monitoring/**"
                    )
            ),
            new ModuleDefinition(
                    "backups",
                    "Backups & Snapshots",
                    "Automated database and volume backup management",
                    "backup-service",
                    List.of(
                            "/api/v1/backups/**",
                            "/api/backups/**"
                    )
            ),
            new ModuleDefinition(
                    "notifications",
                    "Notifications",
                    "Real-time deployment alerts and notification feed",
                    "notification-service",
                    List.of("/api/v1/notifications/**")
            ),
            new ModuleDefinition(
                    "deployments",
                    "Deployments (CI/CD)",
                    "Pipeline triggers, builds, rollouts, and redeployments",
                    "orchestrator-service",
                    List.of(
                            "/api/v1/pipelines/**",
                            "/api/v1/deployments/**"
                    )
            ),
            new ModuleDefinition(
                    "dbaas",
                    "Managed Databases",
                    "Provisioning and managing PostgreSQL, MySQL, MongoDB, and Redis instances",
                    "dbaas-command",
                    List.of(
                            "/api/v1/databases/**",
                            "/api/v1/dbaas/**"
                    )
            ),
            new ModuleDefinition(
                    "gitIntegration",
                    "Git Import & Webhooks",
                    "GitHub/GitLab repository scanning, branches, and auto-deploy webhooks",
                    "git-integration-service",
                    List.of(
                            "/api/v1/git/**",
                            "/api/v1/github/**",
                            "/api/v1/gitlab/**",
                            "/api/v1/webhooks/**"
                    )
            ),
            new ModuleDefinition(
                    "clusterProvisioning",
                    "Cluster Provisioning",
                    "Automated VM and Kubernetes cluster creation via OpenTofu",
                    "provisioner-service",
                    List.of("/api/v1/provisioner/**")
            ),
            new ModuleDefinition(
                    "customDomains",
                    "Custom Domains & DNS",
                    "Custom domain bindings, TLS ingress, and Cloudflare DNS sync",
                    "dns-ingress-service",
                    List.of(
                            "/api/v1/dns/**",
                            "/api/v1/domains/**"
                    )
            )
    );

    @PostConstruct
    public void initDefaultsAndHydrateFromRedis() {
        String now = Instant.now().toString();
        for (ModuleDefinition mod : MODULES) {
            flagStates.put(mod.key(), new FlagState(true, null, now));
        }

        // Best-effort hydration from Redis on startup
        Flux.fromIterable(MODULES)
                .flatMap(mod -> redisTemplate.opsForValue()
                        .get(REDIS_KEY_PREFIX + mod.key())
                        .timeout(Duration.ofSeconds(2))
                        .doOnNext(json -> {
                            try {
                                FlagState loaded = objectMapper.readValue(json, FlagState.class);
                                flagStates.put(mod.key(), loaded);
                                log.info("Hydrated feature flag '{}' from Redis: enabled={}", mod.key(), loaded.enabled());
                            } catch (Exception ex) {
                                log.warn("Could not parse Redis flag for '{}': {}", mod.key(), ex.getMessage());
                            }
                        })
                        .onErrorResume(ex -> Mono.empty())
                )
                .subscribe();
    }

    public Mono<Map<String, CapabilityStatus>> getAllCapabilities() {
        return Flux.fromIterable(MODULES)
                .concatMap(this::resolveCapabilityStatus)
                .collectList()
                .map(list -> {
                    Map<String, CapabilityStatus> map = new LinkedHashMap<>();
                    for (CapabilityStatus status : list) {
                        map.put(status.key(), status);
                    }
                    return map;
                });
    }

    public Mono<CapabilityStatus> setFeatureFlag(String featureKey, boolean enabled, String reason) {
        Optional<ModuleDefinition> match = MODULES.stream()
                .filter(m -> m.key().equalsIgnoreCase(featureKey))
                .findFirst();
        if (match.isEmpty()) {
            return Mono.empty();
        }

        ModuleDefinition mod = match.get();
        String normalizedReason = (!enabled && (reason == null || reason.isBlank()))
                ? mod.label() + " is temporarily disabled by administrator."
                : (enabled ? null : reason.trim());

        FlagState nextState = new FlagState(enabled, normalizedReason, Instant.now().toString());
        flagStates.put(mod.key(), nextState);

        Mono<Void> persistMono = Mono.defer(() -> {
            try {
                String json = objectMapper.writeValueAsString(nextState);
                return redisTemplate.opsForValue()
                        .set(REDIS_KEY_PREFIX + mod.key(), json)
                        .timeout(Duration.ofSeconds(2))
                        .then();
            } catch (Exception ex) {
                log.warn("Failed to serialize feature flag '{}': {}", mod.key(), ex.getMessage());
                return Mono.empty();
            }
        }).onErrorResume(ex -> {
            log.warn("Redis persist failed for feature flag '{}' (kept in memory): {}", mod.key(), ex.getMessage());
            return Mono.empty();
        });

        return persistMono.then(resolveCapabilityStatus(mod));
    }

    /**
     * Checks whether an incoming request path targets a manually disabled feature (Kill Switch).
     */
    public Optional<CapabilityStatus> findDisabledFeatureForPath(String requestPath) {
        if (requestPath == null || requestPath.isBlank()) {
            return Optional.empty();
        }
        for (ModuleDefinition mod : MODULES) {
            FlagState state = flagStates.getOrDefault(mod.key(), new FlagState(true, null, null));
            if (state.enabled()) {
                continue;
            }
            for (String pattern : mod.routePatterns()) {
                if (pathMatcher.match(pattern, requestPath)) {
                    String msg = state.reason() != null && !state.reason().isBlank()
                            ? state.reason()
                            : mod.label() + " is currently disabled.";
                    return Optional.of(new CapabilityStatus(
                            mod.key(),
                            mod.label(),
                            mod.description(),
                            mod.serviceId(),
                            false,
                            true,
                            false,
                            0,
                            msg,
                            state.updatedAt()
                    ));
                }
            }
        }
        return Optional.empty();
    }

    private Mono<CapabilityStatus> resolveCapabilityStatus(ModuleDefinition mod) {
        FlagState state = flagStates.getOrDefault(mod.key(), new FlagState(true, null, null));
        return discoveryClient.getInstances(mod.serviceId())
                .count()
                .timeout(Duration.ofSeconds(2))
                .onErrorReturn(0L)
                .map(count -> {
                    int instances = count.intValue();
                    boolean healthy = instances > 0;
                    boolean available = state.enabled() && healthy;
                    String reason = null;
                    if (!state.enabled()) {
                        reason = state.reason() != null && !state.reason().isBlank()
                                ? state.reason()
                                : mod.label() + " is temporarily disabled.";
                    } else if (!healthy) {
                        reason = mod.label() + " service is currently offline.";
                    }
                    return new CapabilityStatus(
                            mod.key(),
                            mod.label(),
                            mod.description(),
                            mod.serviceId(),
                            state.enabled(),
                            healthy,
                            available,
                            instances,
                            reason,
                            state.updatedAt()
                    );
                });
    }
}

package co.istad.gateway_server.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    @Bean
    @Order(1)
    public SecurityWebFilterChain agentEndpointsSecurity(ServerHttpSecurity http) {
        return http
                .securityMatcher(ServerWebExchangeMatchers.pathMatchers(
                        "/api/v1/clusters/install-agent.yaml",
                        "/api/v1/clusters/agent/ws",
                        "/api/v1/agent/connect",
                        "/ws/notifications",
                        "/ws/notifications/**",
                        "/api/v1/security/runtime-alerts/webhook",
                        "/api/v1/security/policy-reports/webhook",
                        "/api/v1/security/cluster-addons/*/agent-report",
                        "/api/v1/security/cluster-addons/*/agent-uninstall-report",
                        "/api/v1/webhooks/git/**",
                        "/api/v1/project-sources/**"
                ))
                .authorizeExchange(exchange -> exchange.anyExchange().permitAll())
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                .build();
    }

    @Bean
    @Order(2)
    public SecurityWebFilterChain webSecurity(ServerHttpSecurity http) {
        http
                .authorizeExchange(exchange -> exchange
                        // 1. Public health/info & fallback endpoints (do not expose /actuator/env, /beans, /heapdump)
                        .pathMatchers(
                                "/actuator/health",
                                "/actuator/health/**",
                                "/actuator/info",
                                "/fallback/**",
                                "/api/v1/system/capabilities",
                                "/favicon.ico"
                        ).permitAll()

                        // Only for the services among themselves, which do not come through here
                        .pathMatchers("/api/v1/pipelines/*/webhook-deploy").denyAll()

                        // 2. Public IAM authentication & OIDC endpoints (routed to iam-service)
                        .pathMatchers(
                                "/oauth2/**",
                                "/login/**",
                                "/.well-known/**",
                                "/api/v1/auth/**"
                        ).permitAll()

                        // 2b. Cluster Agent endpoints (authenticated by cluster agentToken)
                        .pathMatchers(
                                "/api/v1/clusters/install-agent.yaml",
                                "/api/v1/clusters/agent/ws",
                                "/api/v1/agent/connect"
                        ).permitAll()

                        // 3. Admin-only platform APIs require ADMIN or SUPER_ADMIN role
                        .pathMatchers(
                                "/api/v1/admin/**",
                                "/api/v1/dlq/**",
                                "/api/v1/billing/education-requests/**",
                                "/actuator/**"
                        ).hasAnyRole("ADMIN", "SUPER_ADMIN")

                        // 4. All other microservice APIs require a valid Bearer JWT
                        .anyExchange().authenticated()
                )
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                .logout(ServerHttpSecurity.LogoutSpec::disable)

                // Enforce OAuth2 JWT Resource Server validation + role extraction at the edge
                .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> jwt.jwtAuthenticationConverter(reactiveJwtAuthenticationConverter())));

        return http.build();
    }

    private Converter<Jwt, Mono<AbstractAuthenticationToken>> reactiveJwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter defaultConverter = new JwtGrantedAuthoritiesConverter();
        return jwt -> {
            Set<GrantedAuthority> authorities = new HashSet<>();
            Collection<GrantedAuthority> scopes = defaultConverter.convert(jwt);
            if (scopes != null) {
                authorities.addAll(scopes);
            }
            addRoleAuthorities(authorities, jwt.getClaimAsStringList("authorities"));
            addRoleAuthorities(authorities, jwt.getClaimAsStringList("roles"));
            String principal = jwt.getClaimAsString("preferred_username");
            if (principal == null || principal.isBlank()) {
                principal = jwt.getSubject();
            }
            return Mono.just(new JwtAuthenticationToken(jwt, authorities, principal));
        };
    }

    private void addRoleAuthorities(Set<GrantedAuthority> target, List<String> claims) {
        if (claims == null) {
            return;
        }
        for (String claim : claims) {
            if (claim == null || claim.isBlank()) {
                continue;
            }
            String trimmed = claim.trim();
            target.add(new SimpleGrantedAuthority(trimmed));
            if (!trimmed.startsWith("ROLE_") && !trimmed.startsWith("SCOPE_")) {
                target.add(new SimpleGrantedAuthority("ROLE_" + trimmed));
            }
        }
    }
}

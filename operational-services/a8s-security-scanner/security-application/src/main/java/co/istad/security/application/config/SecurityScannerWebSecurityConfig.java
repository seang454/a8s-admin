package co.istad.security.application.config;

import co.istad.a8scommonsecurity.converter.CustomJwtAuthenticationConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Custom Resource Server security rules for a8s-security-scanner.
 * Permits inbound webhook & internal A8S Agent callback endpoints (which enforce
 * optional X-A8S-Runtime-Token validation inside AdminRuntimeSecurityController)
 * while keeping all user & admin APIs strictly JWT-authenticated.
 */
@Configuration
public class SecurityScannerWebSecurityConfig {

    @Bean
    @Order(50)
    public SecurityFilterChain securityScannerFilterChain(
            HttpSecurity http,
            CustomJwtAuthenticationConverter jwtConverter
    ) throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(
                                "/actuator/health",
                                "/actuator/health/**",
                                "/actuator/info",
                                "/v3/api-docs/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html",
                                "/webjars/**",
                                "/favicon.ico",
                                "/api/v1/security/runtime-alerts/webhook",
                                "/api/v1/security/policy-reports/webhook",
                                "/api/v1/security/cluster-addons/*/agent-report",
                                "/api/v1/security/cluster-addons/*/agent-uninstall-report"
                        ).permitAll()
                        .requestMatchers("/actuator/**").hasAnyRole("ADMIN", "SUPER_ADMIN")
                        .anyRequest().authenticated()
                )
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtConverter))
                );

        return http.build();
    }
}

package co.istad.a8scommonsecurity.config;

import co.istad.a8scommonsecurity.converter.CustomJwtAuthenticationConverter;
import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Standard OAuth2 Resource Server configuration shared by all A8S microservices.
 * It validates JWTs issued by iam-service (port 9090) and secures endpoints statelessly.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class A8sResourceServerSecurityConfig {

    @Bean
    @ConditionalOnMissingBean(CustomJwtAuthenticationConverter.class)
    public CustomJwtAuthenticationConverter customJwtAuthenticationConverter() {
        return new CustomJwtAuthenticationConverter();
    }

    @Bean
    @ConditionalOnMissingBean(WorkspaceOwnershipGuard.class)
    public WorkspaceOwnershipGuard workspaceOwnershipGuard(
            @Value("${a8s.security.workspace-verify-base-url:http://localhost:9999}") String gatewayBaseUrl
    ) {
        return new WorkspaceOwnershipGuard(gatewayBaseUrl);
    }

    @Bean
    @ConditionalOnMissingBean(PlanEntitlementGuard.class)
    public PlanEntitlementGuard planEntitlementGuard(
            @Value("${a8s.security.billing-base-url:http://localhost:20270}") String billingBaseUrl
    ) {
        return new PlanEntitlementGuard(billingBaseUrl);
    }

    @Bean
    @Order(100)
    @ConditionalOnMissingBean(SecurityFilterChain.class)
    public SecurityFilterChain defaultResourceServerFilterChain(HttpSecurity http,
                                                               CustomJwtAuthenticationConverter jwtConverter) throws Exception {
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
                                "/api/v1/webhooks/git/**",
                                "/api/v1/project-sources/**",
                                "/api/v1/pipelines/microservices/webhook-deploy",
                                "/api/v1/pipelines/monolithic/webhook-deploy"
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

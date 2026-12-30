package co.istad.cluster.main.config;

import co.istad.a8scommonsecurity.converter.CustomJwtAuthenticationConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class AgentSecurityConfig {

    @Bean
    @Order(10)
    public SecurityFilterChain agentEndpointsFilterChain(HttpSecurity http) throws Exception {
        http
                .securityMatcher(
                        "/api/v1/clusters/install-agent.yaml",
                        "/api/v1/clusters/agent/ws",
                        "/api/v1/clusters/exec/ws",
                        "/api/v1/agent/connect"
                )
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());

        return http.build();
    }

    @Bean
    @Order(50)
    public SecurityFilterChain clusterSecurityFilterChain(HttpSecurity http,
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
                                "/api/v1/clusters/install-agent.yaml",
                                "/api/v1/clusters/agent/ws",
                                "/api/v1/clusters/exec/ws",
                                // checks a permit itself, see DatabaseBackupJobController
                                "/api/v1/clusters/database-backups/jobs/**",
                                "/api/v1/clusters/database-backups/jobs",
                                "/api/v1/agent/connect"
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

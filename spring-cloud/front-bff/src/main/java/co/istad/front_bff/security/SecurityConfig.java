package co.istad.front_bff.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.ReactiveOAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.WebClientReactiveAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.oidc.web.server.logout.OidcClientInitiatedServerLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.DefaultReactiveOAuth2UserService;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.client.userinfo.ReactiveOAuth2UserService;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.logout.ServerLogoutSuccessHandler;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

@Configuration
@EnableWebFluxSecurity
public class SecurityConfig {

    @Bean
    public SecurityWebFilterChain webSecurity(ServerHttpSecurity http,
                                              ReactiveClientRegistrationRepository clientRegistrationRepository) {

        http.authorizeExchange(exchange -> exchange
                // 1. Static assets and Next.js frontend scripts
                .pathMatchers(
                        "/_next/**",
                        "/static/**",
                        "/favicon.ico",
                        "/**/*.css",
                        "/**/*.js",
                        "/**/*.svg",
                        "/**/*.png",
                        "/**/*.jpg",
                        "/**/*.ico"
                ).permitAll()

                // 2. Monitoring, Public Landing Page, Auth status probe, token-gated agent manifest, HMAC-signed Git webhooks & short-lived links to uploaded projects
                .pathMatchers(
                        "/",
                        "/actuator/**",
                        "/auth/is-authenticated",
                        "/api/v1/clusters/install-agent.yaml",
                        "/api/v1/webhooks/git/**",
                        "/api/v1/project-sources/**"
                ).permitAll()

                // 3. User session endpoints require BFF authentication
                .pathMatchers("/auth/**").authenticated()

                // 4. Proxied API calls accept either an authenticated BFF session or a Bearer token (validated by gateway-server)
                .pathMatchers("/api/v1/**", "/api/backups/**")
                .access((authentication, context) -> {
                    String authHeader = context.getExchange().getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
                    if (authHeader != null && authHeader.startsWith("Bearer ")) {
                        return Mono.just(new AuthorizationDecision(true));
                    }
                    return authentication
                            .map(auth -> (AuthorizationResult) new AuthorizationDecision(auth.isAuthenticated()))
                            .defaultIfEmpty(new AuthorizationDecision(false));
                })

                // 5. Default: allow browser navigation to frontend pages (which can check auth client-side)
                .anyExchange().permitAll()
        );

        http.csrf(ServerHttpSecurity.CsrfSpec::disable);
        http.formLogin(ServerHttpSecurity.FormLoginSpec::disable);
        http.httpBasic(ServerHttpSecurity.HttpBasicSpec::disable);

        // OAuth2 Login with IAM service
        http.oauth2Login(Customizer.withDefaults());

        // Single Sign-Out (OIDC Logout) across BFF and IAM (accept both GET and POST /logout without confirmation page)
        http.logout(logoutSpec -> logoutSpec
                .requiresLogout(ServerWebExchangeMatchers.pathMatchers("/logout"))
                .logoutSuccessHandler(oidcLogoutSuccessHandler(clientRegistrationRepository))
        );

        return http.build();
    }

    /**
     * Resilient WebClient for OAuth2 token exchange & userinfo calls against Cloudflare-fronted
     * auth.seang.shop. Evicts idle connections before Cloudflare's ~60s keep-alive cutoff to
     * prevent SocketException: Connection reset on /login/oauth2/code/*.
     */
    @Bean
    public ReactiveOAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> authorizationCodeTokenResponseClient() {
        WebClientReactiveAuthorizationCodeTokenResponseClient client =
                new WebClientReactiveAuthorizationCodeTokenResponseClient();
        client.setWebClient(createOAuth2WebClient());
        return client;
    }

    @Bean
    public ReactiveOAuth2UserService<OAuth2UserRequest, OAuth2User> oauth2UserService() {
        DefaultReactiveOAuth2UserService userService = new DefaultReactiveOAuth2UserService();
        userService.setWebClient(createOAuth2WebClient());
        return userService;
    }

    private WebClient createOAuth2WebClient() {
        ConnectionProvider provider = ConnectionProvider.builder("oauth2-pool")
                .maxConnections(50)
                .maxIdleTime(Duration.ofSeconds(20))
                .maxLifeTime(Duration.ofMinutes(5))
                .evictInBackground(Duration.ofSeconds(30))
                .build();
        HttpClient httpClient = HttpClient.create(provider)
                .responseTimeout(Duration.ofSeconds(15));
        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    /**
     * OIDC Logout: Clears the BFF session cookie and notifies IAM server (:9090)
     * to invalidate the user session, providing a true Single Sign-Out.
     */
    private ServerLogoutSuccessHandler oidcLogoutSuccessHandler(ReactiveClientRegistrationRepository clientRegistrationRepository) {
        OidcClientInitiatedServerLogoutSuccessHandler handler =
                new OidcClientInitiatedServerLogoutSuccessHandler(clientRegistrationRepository);
        handler.setPostLogoutRedirectUri("{baseUrl}");
        return handler;
    }
}

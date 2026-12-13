package co.istad.gateway_server.filter;

import co.istad.gateway_server.service.FeatureFlagRegistryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Enforces Admin Kill Switches at the edge: if a feature flag is OFF, blocks
 * downstream API calls immediately with HTTP 503 Service Unavailable.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class FeatureFlagGlobalFilter implements GlobalFilter, Ordered {

    private final FeatureFlagRegistryService featureFlagRegistryService;
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        Optional<FeatureFlagRegistryService.CapabilityStatus> disabled =
                featureFlagRegistryService.findDisabledFeatureForPath(path);

        if (disabled.isEmpty()) {
            return chain.filter(exchange);
        }

        FeatureFlagRegistryService.CapabilityStatus cap = disabled.get();
        log.info("Kill switch blocked {} -> feature '{}' is disabled", path, cap.key());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.SERVICE_UNAVAILABLE.value());
        body.put("error", "Feature Disabled");
        body.put("feature", cap.key());
        body.put("message", cap.reason());
        body.put("path", path);

        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(body);
        } catch (Exception ex) {
            bytes = "{\"status\":503,\"message\":\"Feature is currently disabled.\"}".getBytes(StandardCharsets.UTF_8);
        }

        exchange.getResponse().setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(bytes);
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}

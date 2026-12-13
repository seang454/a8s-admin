package co.istad.gateway_server.controller;

import co.istad.gateway_server.service.FeatureFlagRegistryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequiredArgsConstructor
public class SystemCapabilitiesController {

    private final FeatureFlagRegistryService featureFlagRegistryService;

    @GetMapping("/api/v1/system/capabilities")
    public Mono<ResponseEntity<Map<String, Object>>> getCapabilities() {
        return featureFlagRegistryService.getAllCapabilities()
                .map(capabilities -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("timestamp", Instant.now().toString());
                    body.put("capabilities", capabilities);
                    return ResponseEntity.ok(body);
                });
    }

    @PutMapping("/api/v1/admin/system/features/{featureKey}")
    public Mono<ResponseEntity<Map<String, Object>>> updateFeatureFlag(
            @PathVariable String featureKey,
            @RequestBody ToggleFeatureRequest request
    ) {
        return featureFlagRegistryService.setFeatureFlag(featureKey, request.enabled(), request.reason())
                .map(updated -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("ok", true);
                    body.put("capability", updated);
                    return ResponseEntity.ok(body);
                })
                .switchIfEmpty(Mono.just(ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                        "ok", false,
                        "message", "Unknown feature key: " + featureKey
                ))));
    }

    public record ToggleFeatureRequest(
            boolean enabled,
            String reason
    ) {}
}

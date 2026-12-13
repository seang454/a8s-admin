package co.istad.dns.infrastructure.cloudflare.adapter;

import co.istad.dns.service.port.output.DnsProviderPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
public class CloudflareDnsAdapter implements DnsProviderPort {

    private final WebClient webClient;
    private final String apiToken;
    private final String zoneId;

    public CloudflareDnsAdapter(
            @Value("${a8s.cloudflare.api-token:}") String apiToken,
            @Value("${a8s.cloudflare.zone-id:}") String zoneId,
            @Value("${a8s.cloudflare.base-url:https://api.cloudflare.com/client/v4}") String baseUrl
    ) {
        this.apiToken = apiToken != null ? apiToken.trim() : "";
        this.zoneId = zoneId != null ? zoneId.trim() : "";
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("Authorization", "Bearer " + this.apiToken)
                .build();
    }

    private boolean isConfigured() {
        return StringUtils.hasText(apiToken)
                && !"dummy-token".equalsIgnoreCase(apiToken)
                && StringUtils.hasText(zoneId);
    }

    @Override
    @SuppressWarnings("unchecked")
    public String createRecord(String hostname, String type, String target, int ttl, boolean proxied) {
        String normalizedType = StringUtils.hasText(type) ? type.trim().toUpperCase() : "A";
        String normalizedHost = hostname != null ? hostname.trim() : "";
        String normalizedTarget = target != null ? target.trim() : "";
        int effectiveTtl = ttl > 0 ? ttl : 1; // 1 = Auto in Cloudflare

        if (!isConfigured()) {
            log.warn("Cloudflare API token or zone-id not configured (set CLOUDFLARE_API_TOKEN & CLOUDFLARE_ZONE_ID). Skipping live DNS sync for {} -> {}",
                    normalizedHost, normalizedTarget);
            return "cf_local_" + UUID.randomUUID().toString().substring(0, 8);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", normalizedType);
        body.put("name", normalizedHost);
        body.put("content", normalizedTarget);
        body.put("ttl", effectiveTtl);
        body.put("proxied", proxied);

        try {
            String existingId = findExistingRecordId(normalizedHost, normalizedType);
            Map<String, Object> response;
            if (existingId != null) {
                log.info("Updating existing Cloudflare DNS record {} ({} {} -> {})",
                        existingId, normalizedType, normalizedHost, normalizedTarget);
                response = webClient.put()
                        .uri("/zones/{zoneId}/dns_records/{recordId}", zoneId, existingId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(body)
                        .retrieve()
                        .bodyToMono(Map.class)
                        .block();
            } else {
                log.info("Creating Cloudflare DNS record: {} {} -> {} (proxied={})",
                        normalizedType, normalizedHost, normalizedTarget, proxied);
                response = webClient.post()
                        .uri("/zones/{zoneId}/dns_records", zoneId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(body)
                        .retrieve()
                        .bodyToMono(Map.class)
                        .block();
            }

            if (response != null && response.get("result") instanceof Map<?, ?> result && result.get("id") != null) {
                String cfId = String.valueOf(result.get("id"));
                log.info("Synced Cloudflare DNS record {} -> {} (id={})", normalizedHost, normalizedTarget, cfId);
                return cfId;
            }
            return existingId != null ? existingId : "cf_synced_" + UUID.randomUUID().toString().substring(0, 8);
        } catch (Exception ex) {
            log.error("Failed to sync DNS record {} -> {} to Cloudflare: {}", normalizedHost, normalizedTarget, ex.getMessage());
            throw new IllegalStateException("Cloudflare DNS sync failed for " + normalizedHost + ": " + ex.getMessage(), ex);
        }
    }

    @Override
    public void deleteRecord(String recordId) {
        if (!isConfigured() || !StringUtils.hasText(recordId)) {
            log.info("Skipping Cloudflare delete for recordId='{}' (not configured or blank)", recordId);
            return;
        }
        try {
            log.info("Deleting Cloudflare DNS record: {}", recordId);
            webClient.delete()
                    .uri("/zones/{zoneId}/dns_records/{recordId}", zoneId, recordId)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
        } catch (Exception ex) {
            log.warn("Failed to delete Cloudflare DNS record {}: {}", recordId, ex.getMessage());
        }
    }

    @Override
    public void deleteByHostname(String hostname, String type) {
        if (!isConfigured() || !StringUtils.hasText(hostname)) {
            return;
        }
        String normalizedType = StringUtils.hasText(type) ? type.trim().toUpperCase() : "A";
        String existingId = findExistingRecordId(hostname.trim(), normalizedType);
        if (existingId != null) {
            deleteRecord(existingId);
        }
    }

    @SuppressWarnings("unchecked")
    private String findExistingRecordId(String hostname, String type) {
        try {
            Map<String, Object> listResp = webClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/zones/{zoneId}/dns_records")
                            .queryParam("name", hostname)
                            .queryParam("type", type)
                            .build(zoneId))
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            if (listResp != null && listResp.get("result") instanceof List<?> results && !results.isEmpty()) {
                Object first = results.getFirst();
                if (first instanceof Map<?, ?> rec && rec.get("id") != null) {
                    return String.valueOf(rec.get("id"));
                }
            }
        } catch (Exception ex) {
            log.debug("Cloudflare lookup for {} ({}) failed: {}", hostname, type, ex.getMessage());
        }
        return null;
    }
}

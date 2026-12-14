package co.istad.security.infrastructure.scanners.adapter;

import co.istad.security.service.port.output.ImageSignaturePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Hexagonal Outbound Adapter that checks Harbor OCI artifact accessories
 * for cryptographic image signatures (Cosign).
 */
@Slf4j
@Component
public class HarborImageSignatureAdapter implements ImageSignaturePort {

    private static final ParameterizedTypeReference<List<Map<String, Object>>> LIST_OF_MAP =
            new ParameterizedTypeReference<>() {};

    private final RestClient restClient;
    private final String harborProject;
    private final boolean configured;

    public HarborImageSignatureAdapter(
            @Value("${a8s.harbor.base-url:https://harbor-production.seang.shop}") String baseUrl,
            @Value("${a8s.harbor.username:}") String username,
            @Value("${a8s.harbor.password:}") String password,
            @Value("${a8s.harbor.project:microservices-deployment}") String harborProject
    ) {
        this.harborProject = StringUtils.hasText(harborProject) ? harborProject.trim() : "microservices-deployment";
        this.configured = StringUtils.hasText(baseUrl) && StringUtils.hasText(username) && StringUtils.hasText(password);

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(6));
        factory.setReadTimeout(Duration.ofSeconds(8));

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(baseUrl == null ? "" : baseUrl.replaceAll("/+$", ""))
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);

        if (this.configured) {
            String basic = Base64.getEncoder().encodeToString((username.trim() + ":" + password.trim()).getBytes(StandardCharsets.UTF_8));
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Basic " + basic);
        }

        this.restClient = builder.build();
    }

    @Override
    public Map<String, Object> getWorkspaceSignedImages(String workspaceNamespace, String projectName) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", configured);
        if (!configured) {
            result.put("signedCount", 0);
            result.put("totalServices", 0);
            result.put("services", Map.of());
            return result;
        }

        try {
            List<Map<String, Object>> repos = restClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/api/v2.0/projects/{project}/repositories")
                            .queryParam("page_size", 100)
                            .build(harborProject))
                    .retrieve()
                    .body(LIST_OF_MAP);

            Map<String, Map<String, Object>> services = new LinkedHashMap<>();
            int signedCount = 0;
            String projLower = projectName == null ? "" : projectName.trim().toLowerCase(Locale.ROOT);
            String wsSuffix = extractSuffix(workspaceNamespace);

            if (repos != null) {
                for (Map<String, Object> repo : repos) {
                    String fullName = String.valueOf(repo.getOrDefault("name", ""));
                    String lowerName = fullName.toLowerCase(Locale.ROOT);
                    if (!projLower.isEmpty() && !lowerName.contains(projLower)) {
                        continue;
                    }
                    if (!wsSuffix.isEmpty() && !lowerName.contains(wsSuffix) && !projLower.isEmpty() && !lowerName.contains(projLower)) {
                        continue;
                    }

                    String repoPath = fullName.startsWith(harborProject + "/")
                            ? fullName.substring(harborProject.length() + 1)
                            : fullName;
                    String encodedRepo = URLEncoder.encode(repoPath, StandardCharsets.UTF_8);
                    String serviceName = repoPath.contains("/") ? repoPath.substring(repoPath.lastIndexOf('/') + 1) : repoPath;

                    boolean isSigned = false;
                    String latestTag = "";
                    String digest = "";

                    try {
                        List<Map<String, Object>> artifacts = restClient.get()
                                .uri("/api/v2.0/projects/" + harborProject + "/repositories/" + encodedRepo + "/artifacts?page_size=5&with_accessory=true&with_tag=true")
                                .retrieve()
                                .body(LIST_OF_MAP);

                        if (artifacts != null && !artifacts.isEmpty()) {
                            Map<String, Object> latest = artifacts.get(0);
                            digest = String.valueOf(latest.getOrDefault("digest", ""));
                            if (latest.get("tags") instanceof List<?> tags && !tags.isEmpty() && tags.get(0) instanceof Map<?, ?> tagMap) {
                                latestTag = String.valueOf(tagMap.get("name"));
                            }
                            if (latest.get("accessories") instanceof List<?> accs) {
                                for (Object acc : accs) {
                                    if (acc instanceof Map<?, ?> am) {
                                        String type = String.valueOf(am.get("type")).toLowerCase(Locale.ROOT);
                                        if (type.contains("signature") || type.contains("cosign")) {
                                            isSigned = true;
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Exception ex) {
                        log.debug("Could not inspect Harbor artifacts for {}: {}", repoPath, ex.getMessage());
                    }

                    if (isSigned) signedCount++;
                    Map<String, Object> svcInfo = new LinkedHashMap<>();
                    svcInfo.put("serviceName", serviceName);
                    svcInfo.put("signed", isSigned);
                    svcInfo.put("tag", latestTag);
                    svcInfo.put("digest", digest);
                    services.put(serviceName, svcInfo);
                }
            }

            result.put("signedCount", signedCount);
            result.put("totalServices", services.size());
            result.put("services", services);
        } catch (Exception ex) {
            log.warn("Harbor signature lookup failed: {}", ex.getMessage());
            result.put("signedCount", 0);
            result.put("totalServices", 0);
            result.put("services", Map.of());
        }

        return result;
    }

    private String extractSuffix(String ws) {
        if (!StringUtils.hasText(ws)) return "";
        int idx = ws.lastIndexOf('-');
        if (idx < 0 || idx + 1 >= ws.length()) return "";
        return ws.substring(idx + 1).toLowerCase(Locale.ROOT);
    }
}

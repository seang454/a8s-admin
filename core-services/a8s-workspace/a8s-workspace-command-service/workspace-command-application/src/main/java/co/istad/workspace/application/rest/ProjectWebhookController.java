package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@RestController
@RequiredArgsConstructor
@Slf4j
public class ProjectWebhookController {

    private final GetProjectUseCase getProjectUseCase;
    private final MicroserviceCanvasController microserviceCanvasController;
    private final ProjectSettingsController projectSettingsController;
    private final ObjectMapper objectMapper;

    @Value("${platform.default-domain:seang.shop}")
    private String defaultPlatformDomain;

    @Value("${platform.webhook-base-url:}")
    private String configuredWebhookBaseUrl;

    @Value("${a8s.internal-webhook-key:a8s-internal-webhook-dispatch-key}")
    private String internalWebhookKey;

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<UUID, WebhookState> webhookStore = new ConcurrentHashMap<>();
    private final java.nio.file.Path webhookStoreFile = java.nio.file.Paths.get(
            System.getProperty("user.home"), ".a8s", "webhooks.json"
    );

    @jakarta.annotation.PostConstruct
    void loadPersistedWebhooks() {
        try {
            if (java.nio.file.Files.exists(webhookStoreFile)) {
                Map<String, WebhookState> loaded = objectMapper.readValue(
                        webhookStoreFile.toFile(),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, WebhookState>>() {}
                );
                if (loaded != null) {
                    loaded.forEach((k, v) -> {
                        try {
                            webhookStore.put(UUID.fromString(k), v);
                        } catch (Exception ignored) {
                        }
                    });
                    log.info("Loaded {} persisted webhook config(s) from {}", webhookStore.size(), webhookStoreFile);
                }
            }
        } catch (Exception ex) {
            log.warn("Could not load persisted webhooks from {}: {}", webhookStoreFile, ex.getMessage());
        }
    }

    private synchronized void persistWebhooks() {
        try {
            java.nio.file.Files.createDirectories(webhookStoreFile.getParent());
            Map<String, WebhookState> serializable = new LinkedHashMap<>();
            webhookStore.forEach((k, v) -> serializable.put(k.toString(), v));
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(webhookStoreFile.toFile(), serializable);
        } catch (Exception ex) {
            log.warn("Could not persist webhooks to {}: {}", webhookStoreFile, ex.getMessage());
        }
    }

    public static class WebhookState {
        public String name;
        public String branch;
        public boolean autoDeployEnabled;
        public String autoDeployTrigger; // BRANCH | RELEASE
        public String releaseTagPattern;
        public String releaseTriggerMode; // PUBLISHED_RELEASE | TAG_PUSH | BOTH
        public boolean webhookConfigured;
        public String secret;
        public String updatedAt;
        public String lastDeliveryAt;
        public String lastDeliveryEvent;
        public String lastDeliveryStatus;
    }

    public record ConfigureWebhookRequest(
            String name,
            String branch,
            Boolean autoDeployEnabled,
            String autoDeployTrigger,
            String releaseTagPattern,
            String releaseTriggerMode,
            Boolean rotateSecret
    ) {}

    @GetMapping({
            "/api/v1/projects/microservices/{projectId}/webhook",
            "/api/v1/projects/{projectId}/webhook"
    })
    public ResponseEntity<Map<String, Object>> getWebhook(
            @PathVariable UUID projectId,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(projectId).orElse(null);
        if (project == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Project not found."));
        }
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Forbidden."));
        }

        WebhookState state = webhookStore.computeIfAbsent(projectId, id -> {
            WebhookState created = createDefaultState(project);
            return created;
        });
        persistWebhooks();
        return ResponseEntity.ok(toResponsePayload(project, state));
    }

    @PostMapping({
            "/api/v1/projects/microservices/{projectId}/webhook",
            "/api/v1/projects/{projectId}/webhook"
    })
    public ResponseEntity<Map<String, Object>> configureWebhook(
            @PathVariable UUID projectId,
            @RequestBody(required = false) ConfigureWebhookRequest request,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(projectId).orElse(null);
        if (project == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Project not found."));
        }
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Forbidden."));
        }

        WebhookState state = webhookStore.computeIfAbsent(projectId, id -> createDefaultState(project));

        if (request != null) {
            if (StringUtils.hasText(request.name())) {
                state.name = request.name().trim();
            }
            if (StringUtils.hasText(request.branch())) {
                state.branch = request.branch().trim();
            }
            if (request.autoDeployEnabled() != null) {
                state.autoDeployEnabled = request.autoDeployEnabled();
            }
            if (StringUtils.hasText(request.autoDeployTrigger())) {
                String normalizedTrigger = request.autoDeployTrigger().trim().toUpperCase(Locale.ROOT);
                state.autoDeployTrigger = "RELEASE".equals(normalizedTrigger) ? "RELEASE" : "BRANCH";
            }
            if (request.releaseTagPattern() != null) {
                state.releaseTagPattern = request.releaseTagPattern().trim();
            }
            if (StringUtils.hasText(request.releaseTriggerMode())) {
                String normalizedMode = request.releaseTriggerMode().trim().toUpperCase(Locale.ROOT);
                if (Set.of("PUBLISHED_RELEASE", "TAG_PUSH", "BOTH").contains(normalizedMode)) {
                    state.releaseTriggerMode = normalizedMode;
                }
            }
            if (Boolean.TRUE.equals(request.rotateSecret()) || !StringUtils.hasText(state.secret)) {
                state.secret = generateWebhookSecret();
            }
        }

        state.webhookConfigured = true;
        state.updatedAt = Instant.now().toString();
        persistWebhooks();

        log.info("Configured {} webhook for project {} (branch={}, autoDeploy={}, mode={})",
                state.autoDeployTrigger, projectId, state.branch, state.autoDeployEnabled, state.releaseTriggerMode);

        return ResponseEntity.ok(toResponsePayload(project, state));
    }

    /**
     * Public incoming Git webhook receiver (authenticated via HMAC-SHA256 X-Hub-Signature-256 or GitLab X-Gitlab-Token).
     */
    @PostMapping("/api/v1/webhooks/git/{projectId}")
    public ResponseEntity<Map<String, Object>> receiveGitWebhook(
            @PathVariable UUID projectId,
            @RequestHeader(value = "X-GitHub-Event", required = false) String githubEvent,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String githubSignature,
            @RequestHeader(value = "X-Gitlab-Event", required = false) String gitlabEvent,
            @RequestHeader(value = "X-Gitlab-Token", required = false) String gitlabToken,
            @RequestBody(required = false) String rawPayload
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(projectId).orElse(null);
        if (project == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("status", "error", "message", "Project not found."));
        }

        WebhookState state = webhookStore.get(projectId);
        if (state == null || !StringUtils.hasText(state.secret)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("status", "ignored", "message", "Webhook is not configured for this project."));
        }

        String payload = rawPayload != null ? rawPayload : "";

        // 1. Verify HMAC-SHA256 (GitHub) or Token (GitLab)
        if (!verifyWebhookSignature(state.secret, payload, githubSignature, gitlabToken)) {
            log.warn("Rejected Git webhook for project {}: invalid signature/token", projectId);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("status", "unauthorized", "message", "Invalid webhook signature."));
        }

        String eventType = resolveNormalizedEvent(githubEvent, gitlabEvent);
        state.lastDeliveryAt = Instant.now().toString();
        state.lastDeliveryEvent = eventType;

        // 2. Handle GitHub ping event
        if ("ping".equals(eventType)) {
            state.lastDeliveryStatus = "pong";
            log.info("Received Git webhook ping for project {}", projectId);
            return ResponseEntity.ok(Map.of(
                    "status", "pong",
                    "projectId", projectId.toString(),
                    "message", "A8S webhook endpoint verified."
            ));
        }

        // 3. Check if auto-deploy is enabled
        if (!state.autoDeployEnabled) {
            state.lastDeliveryStatus = "ignored (auto-deploy paused)";
            return ResponseEntity.ok(Map.of(
                    "status", "ignored",
                    "reason", "Automatic redeploy is currently disabled for this project."
            ));
        }

        // 4. Parse JSON payload and match branch / release / tag rules
        JsonNode root;
        try {
            root = StringUtils.hasText(payload) ? objectMapper.readTree(payload) : objectMapper.createObjectNode();
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("status", "error", "message", "Invalid JSON payload."));
        }

        String ref = root.path("ref").asText("");
        boolean isTagPush = ref.startsWith("refs/tags/") || "tag_push".equals(eventType);
        boolean isBranchPush = ref.startsWith("refs/heads/");
        boolean isPublishedRelease = "release".equals(eventType)
                && ("published".equalsIgnoreCase(root.path("action").asText("published"))
                    || "create".equalsIgnoreCase(root.path("action").asText("")));

        String deployRef = null;

        if ("BRANCH".equalsIgnoreCase(state.autoDeployTrigger)) {
            if (!isBranchPush) {
                state.lastDeliveryStatus = "ignored (not a branch push)";
                return ResponseEntity.ok(Map.of("status", "ignored", "reason", "Branch mode ignores non-branch events."));
            }
            String pushedBranch = ref.substring("refs/heads/".length());
            String trackedBranch = StringUtils.hasText(state.branch) ? state.branch.trim() : "master";
            if (!pushedBranch.equals(trackedBranch)) {
                state.lastDeliveryStatus = "ignored (branch " + pushedBranch + " != " + trackedBranch + ")";
                return ResponseEntity.ok(Map.of(
                        "status", "ignored",
                        "reason", "Push to branch '" + pushedBranch + "' does not match tracked branch '" + trackedBranch + "'."
                ));
            }
            deployRef = pushedBranch;
        } else {
            // RELEASE trigger mode
            String tagName = null;
            if (isPublishedRelease && ("PUBLISHED_RELEASE".equalsIgnoreCase(state.releaseTriggerMode)
                    || "BOTH".equalsIgnoreCase(state.releaseTriggerMode))) {
                tagName = root.path("release").path("tag_name").asText(root.path("tag").asText(""));
            } else if (isTagPush && ("TAG_PUSH".equalsIgnoreCase(state.releaseTriggerMode)
                    || "BOTH".equalsIgnoreCase(state.releaseTriggerMode))) {
                tagName = ref.startsWith("refs/tags/") ? ref.substring("refs/tags/".length()) : ref;
            }

            if (!StringUtils.hasText(tagName)) {
                state.lastDeliveryStatus = "ignored (event " + eventType + " did not match release source)";
                return ResponseEntity.ok(Map.of(
                        "status", "ignored",
                        "reason", "Event did not match release trigger mode " + state.releaseTriggerMode + "."
                ));
            }

            if (StringUtils.hasText(state.releaseTagPattern) && !matchesGlob(tagName, state.releaseTagPattern)) {
                state.lastDeliveryStatus = "ignored (tag " + tagName + " != " + state.releaseTagPattern + ")";
                return ResponseEntity.ok(Map.of(
                        "status", "ignored",
                        "reason", "Tag '" + tagName + "' did not match pattern '" + state.releaseTagPattern + "'."
                ));
            }
            deployRef = tagName.startsWith("refs/tags/") ? tagName : "refs/tags/" + tagName;
        }

        // 5. Trigger real Jenkins redeploy asynchronously so GitHub gets 202 Accepted well within its 10s webhook timeout!
        final String finalDeployRef = deployRef;
        state.lastDeliveryStatus = "triggered (" + finalDeployRef + ")";
        log.info("Git webhook matched for project {} (event={}, ref={}) — dispatching async redeploy!", projectId, eventType, finalDeployRef);

        java.util.concurrent.CompletableFuture.runAsync(() -> {
            try {
                ResponseEntity<Map<String, Object>> deployResp = "MONOLITHIC".equalsIgnoreCase(project.getArchitectureType())
                        ? projectSettingsController.redeployAfterPush(project, finalDeployRef, internalWebhookKey)
                        : microserviceCanvasController.triggerWebhookRedeploy(projectId, finalDeployRef, internalWebhookKey);
                Map<String, Object> answer = deployResp.getBody() != null ? deployResp.getBody() : Map.of();
                if (!deployResp.getStatusCode().is2xxSuccessful() || Boolean.FALSE.equals(answer.get("triggered"))) {
                    state.lastDeliveryStatus = "failed (" + answer.getOrDefault("message", deployResp.getStatusCode().value()) + ")";
                    log.warn("Webhook redeploy of project {} did not start: {}", projectId, state.lastDeliveryStatus);
                }
            } catch (Exception ex) {
                state.lastDeliveryStatus = "failed (The build could not be started.)";
                log.error("Async webhook redeploy failed for project {}: {}", projectId, ex.getMessage());
            } finally {
                persistWebhooks();
            }
        });

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "triggered");
        out.put("projectId", projectId.toString());
        out.put("event", eventType);
        out.put("ref", finalDeployRef);
        out.put("message", "Redeploy dispatched to pipeline orchestrator.");
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(out);
    }

    private boolean verifyWebhookSignature(String secret, String rawBody, String githubSigHeader, String gitlabTokenHeader) {
        if (StringUtils.hasText(gitlabTokenHeader)) {
            return MessageDigest.isEqual(
                    gitlabTokenHeader.trim().getBytes(StandardCharsets.UTF_8),
                    secret.getBytes(StandardCharsets.UTF_8)
            );
        }
        if (StringUtils.hasText(githubSigHeader) && githubSigHeader.startsWith("sha256=")) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                byte[] digest = mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8));
                StringBuilder hex = new StringBuilder("sha256=");
                for (byte b : digest) {
                    hex.append(String.format("%02x", b));
                }
                return MessageDigest.isEqual(
                        hex.toString().getBytes(StandardCharsets.UTF_8),
                        githubSigHeader.trim().getBytes(StandardCharsets.UTF_8)
                );
            } catch (Exception ex) {
                log.error("HMAC-SHA256 verification error: {}", ex.getMessage());
                return false;
            }
        }
        return false;
    }

    private String resolveNormalizedEvent(String githubEvent, String gitlabEvent) {
        if (StringUtils.hasText(githubEvent)) {
            return githubEvent.trim().toLowerCase(Locale.ROOT);
        }
        if (StringUtils.hasText(gitlabEvent)) {
            String gl = gitlabEvent.trim().toLowerCase(Locale.ROOT);
            if (gl.contains("tag push")) return "tag_push";
            if (gl.contains("release")) return "release";
            if (gl.contains("push")) return "push";
            return gl;
        }
        return "push";
    }

    private boolean matchesGlob(String value, String globPattern) {
        StringBuilder regex = new StringBuilder("^");
        for (char c : globPattern.trim().toCharArray()) {
            if (c == '*') regex.append(".*");
            else if (c == '?') regex.append('.');
            else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) regex.append('\\').append(c);
            else regex.append(c);
        }
        regex.append('$');
        return Pattern.compile(regex.toString()).matcher(value).matches();
    }

    private WebhookState createDefaultState(ProjectAggregate project) {
        WebhookState state = new WebhookState();
        state.name = (StringUtils.hasText(project.getName()) ? project.getName().trim() : "project") + "-webhook";
        state.branch = StringUtils.hasText(project.getBranch()) ? project.getBranch().trim() : "master";
        state.autoDeployEnabled = project.isAutoDeployEnabled();
        state.autoDeployTrigger = "BRANCH";
        state.releaseTagPattern = "";
        state.releaseTriggerMode = "BOTH";
        state.webhookConfigured = false;
        state.secret = generateWebhookSecret();
        state.updatedAt = Instant.now().toString();
        return state;
    }

    private Map<String, Object> toResponsePayload(ProjectAggregate project, WebhookState state) {
        String baseUrl = StringUtils.hasText(configuredWebhookBaseUrl)
                ? configuredWebhookBaseUrl.replaceAll("/+$", "")
                : "https://app." + (StringUtils.hasText(defaultPlatformDomain) ? defaultPlatformDomain.trim() : "seang.shop");
        String payloadUrl = baseUrl + "/api/v1/webhooks/git/" + project.getId();

        String repoProvider = StringUtils.hasText(project.getRepoProvider())
                ? project.getRepoProvider().trim().toUpperCase(Locale.ROOT)
                : "GITHUB";

        String events = resolveEventsLabel(state.autoDeployTrigger, state.releaseTriggerMode);

        Map<String, Object> webhookObj = new LinkedHashMap<>();
        webhookObj.put("url", payloadUrl);
        webhookObj.put("secret", state.secret);
        webhookObj.put("events", events);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.getId().toString());
        body.put("repoProvider", repoProvider);
        body.put("repoFullName", null);
        body.put("branch", state.branch);
        body.put("name", state.name);
        body.put("autoDeployEnabled", state.autoDeployEnabled);
        body.put("autoDeployTrigger", state.autoDeployTrigger);
        body.put("releaseTagPattern", state.releaseTagPattern);
        body.put("releaseTriggerMode", state.releaseTriggerMode);
        body.put("webhookConfigured", state.webhookConfigured);
        body.put("webhookProviderId", state.webhookConfigured ? "a8s-wh-" + project.getId().toString().substring(0, 8) : null);
        body.put("webhookAutoCreated", state.webhookConfigured);
        body.put("syncedProvider", state.webhookConfigured);
        body.put("lastDeliveryAt", state.lastDeliveryAt);
        body.put("lastDeliveryEvent", state.lastDeliveryEvent);
        body.put("lastDeliveryStatus", state.lastDeliveryStatus);
        body.put("webhook", webhookObj);
        return body;
    }

    private String resolveEventsLabel(String trigger, String releaseMode) {
        if ("RELEASE".equalsIgnoreCase(trigger)) {
            if ("PUBLISHED_RELEASE".equalsIgnoreCase(releaseMode)) {
                return "release";
            }
            if ("TAG_PUSH".equalsIgnoreCase(releaseMode)) {
                return "push (tags)";
            }
            return "release, push (tags)";
        }
        return "push";
    }

    private String generateWebhookSecret() {
        byte[] bytes = new byte[24];
        secureRandom.nextBytes(bytes);
        StringBuilder sb = new StringBuilder("whsec_");
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}

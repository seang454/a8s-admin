package co.istad.security.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.security.service.port.input.CodeQualityUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping({
        "/api/v1/projects/{projectId}/code-quality",
        "/api/v1/projects/{projectId}/sonarqube"
})
@RequiredArgsConstructor
public class ProjectCodeQualityController {

    private final CodeQualityUseCase codeQualityUseCase;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;

    @GetMapping("/components")
    public ResponseEntity<Map<String, Object>> listComponents(
            @PathVariable UUID projectId,
            @RequestParam(required = false, defaultValue = "") String prefix,
            @RequestParam(required = false, defaultValue = "") String fallbackName,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, prefix, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.listComponents(prefix, fallbackName));
    }

    @GetMapping("/info")
    public ResponseEntity<Map<String, Object>> getProjectInfo(
            @PathVariable UUID projectId,
            @RequestParam String componentKey,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, componentKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getProjectInfo(componentKey));
    }

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> getOverview(
            @PathVariable UUID projectId,
            @RequestParam String componentKey,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, componentKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getOverview(componentKey));
    }

    @GetMapping("/issues")
    public ResponseEntity<Map<String, Object>> searchIssues(
            @PathVariable UUID projectId,
            @RequestParam String componentKey,
            @RequestParam Map<String, String> allParams,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, componentKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.searchIssues(componentKey, allParams));
    }

    @GetMapping("/source")
    public ResponseEntity<Map<String, Object>> getSourceLines(
            @PathVariable UUID projectId,
            @RequestParam String fileKey,
            @RequestParam(required = false) Integer from,
            @RequestParam(required = false) Integer to,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, fileKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getSourceLines(fileKey, from, to));
    }

    @GetMapping("/rules")
    public ResponseEntity<Map<String, Object>> getRuleDetails(
            @PathVariable UUID projectId,
            @RequestParam String ruleKey,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getRuleDetails(ruleKey));
    }

    @GetMapping("/issues/{issueKey}/changelog")
    public ResponseEntity<Map<String, Object>> getIssueChangelog(
            @PathVariable UUID projectId,
            @PathVariable String issueKey,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getIssueChangelog(issueKey));
    }

    @PostMapping("/issues/{issueKey}/transition")
    public ResponseEntity<Map<String, Object>> transitionIssue(
            @PathVariable UUID projectId,
            @PathVariable String issueKey,
            @RequestBody Map<String, String> body,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String transition = body.getOrDefault("transition", "");
        return ResponseEntity.ok(codeQualityUseCase.transitionIssue(issueKey, transition));
    }

    @PostMapping("/issues/{issueKey}/comment")
    public ResponseEntity<Map<String, Object>> addIssueComment(
            @PathVariable UUID projectId,
            @PathVariable String issueKey,
            @RequestBody Map<String, String> body,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String text = body.getOrDefault("text", "");
        return ResponseEntity.ok(codeQualityUseCase.addIssueComment(issueKey, text));
    }

    @PostMapping("/issues/bulk-change")
    public ResponseEntity<Map<String, Object>> bulkChangeIssues(
            @PathVariable UUID projectId,
            @RequestBody BulkChangeRequest body,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.bulkChangeIssues(
                body.issueKeys() == null ? List.of() : body.issueKeys(),
                body.transition(),
                body.addTags() == null ? List.of() : body.addTags()
        ));
    }

    @GetMapping("/hotspots")
    public ResponseEntity<Map<String, Object>> searchHotspots(
            @PathVariable UUID projectId,
            @RequestParam String componentKey,
            @RequestParam Map<String, String> allParams,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, componentKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.searchHotspots(componentKey, allParams));
    }

    @GetMapping("/hotspots/{hotspotKey}")
    public ResponseEntity<Map<String, Object>> getHotspotDetail(
            @PathVariable UUID projectId,
            @PathVariable String hotspotKey,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getHotspotDetail(hotspotKey));
    }

    @PostMapping("/hotspots/{hotspotKey}/status")
    public ResponseEntity<Map<String, Object>> changeHotspotStatus(
            @PathVariable UUID projectId,
            @PathVariable String hotspotKey,
            @RequestBody Map<String, String> body,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.changeHotspotStatus(
                hotspotKey,
                body.getOrDefault("status", "TO_REVIEW"),
                body.get("resolution"),
                body.get("comment")
        ));
    }

    @GetMapping("/code")
    public ResponseEntity<Map<String, Object>> getCodeTree(
            @PathVariable UUID projectId,
            @RequestParam String componentKey,
            @RequestParam(required = false) String q,
            @RequestParam(required = false, defaultValue = "children") String strategy,
            @RequestParam(required = false) String metricKeys,
            @RequestParam(required = false, defaultValue = "1") Integer p,
            @RequestParam(required = false, defaultValue = "100") Integer ps,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, componentKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getCodeTree(componentKey, q, strategy, metricKeys, p, ps));
    }

    @GetMapping("/measures")
    public ResponseEntity<Map<String, Object>> getMeasuresDetail(
            @PathVariable UUID projectId,
            @RequestParam String componentKey,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, componentKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getMeasuresDetail(componentKey));
    }

    @GetMapping("/activity")
    public ResponseEntity<Map<String, Object>> getActivity(
            @PathVariable UUID projectId,
            @RequestParam String componentKey,
            @RequestParam(required = false) String metrics,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            Authentication authentication
    ) {
        if (!canAccessScopedKey(projectId, componentKey, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(codeQualityUseCase.getActivity(componentKey, metrics, from, to));
    }

    /**
     * Multi-tenant defense-in-depth guard: verifies both project ownership and that any
     * workspace-namespaced componentKey/fileKey (ws-<user>-<shortId>-...) belongs to the caller.
     */
    private boolean canAccessScopedKey(UUID projectId, String keyOrPrefix, Authentication authentication) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return false;
        }
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return true;
        }
        if (keyOrPrefix == null || keyOrPrefix.isBlank()) {
            return true;
        }
        String projectPart = keyOrPrefix.contains(":")
                ? keyOrPrefix.substring(0, keyOrPrefix.indexOf(':'))
                : keyOrPrefix;
        String lower = projectPart.trim().toLowerCase();
        if (!lower.startsWith("ws-")) {
            return true;
        }

        UUID callerId = TenantSecurityUtils.resolveCallerUserId(authentication);
        if (callerId != null) {
            String shortId = callerId.toString().replace("-", "").substring(0, 6).toLowerCase();
            if (lower.contains("-" + shortId + "-") || lower.endsWith("-" + shortId)) {
                return true;
            }
        }
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            String username = jwt.getClaimAsString("preferred_username");
            if (username != null && !username.isBlank()) {
                String slug = username.trim().toLowerCase().replaceAll("[^a-z0-9-]+", "-");
                if (lower.startsWith("ws-" + slug + "-")) {
                    return true;
                }
            }
        }
        return false;
    }

    public record BulkChangeRequest(
            List<String> issueKeys,
            String transition,
            List<String> addTags
    ) {}
}

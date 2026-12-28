package co.istad.security.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.security.service.port.input.SecurityPostureUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Inbound REST Adapter for:
 *  1) Runtime Intrusion Alert webhook receiver (Falcosidekick -> MongoDB)
 *  2) Cluster Policy Compliance sync webhook (Kyverno PolicyReport -> MongoDB)
 *  3) Admin-only Runtime Security & Cluster Policy Compliance APIs
 */
@RestController
@RequiredArgsConstructor
public class AdminRuntimeSecurityController {

    private final SecurityPostureUseCase securityPostureUseCase;

    @Value("${a8s.runtime-security.webhook-token:}")
    private String webhookToken;

    @PostMapping("/api/v1/security/runtime-alerts/webhook")
    public ResponseEntity<Map<String, Object>> receiveRuntimeAlertWebhook(
            @RequestHeader(value = "X-A8S-Runtime-Token", required = false) String providedToken,
            @RequestBody Map<String, Object> payload
    ) {
        if (StringUtils.hasText(webhookToken) && !webhookToken.equals(providedToken)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Invalid webhook token"));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(securityPostureUseCase.ingestRuntimeAlert(payload));
    }

    @PostMapping("/api/v1/security/policy-reports/webhook")
    public ResponseEntity<Map<String, Object>> receivePolicyComplianceWebhook(
            @RequestHeader(value = "X-A8S-Runtime-Token", required = false) String providedToken,
            @RequestBody Map<String, Object> payload
    ) {
        if (StringUtils.hasText(webhookToken) && !webhookToken.equals(providedToken)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Invalid webhook token"));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(securityPostureUseCase.ingestPolicyCompliance(payload));
    }

    @GetMapping("/api/v1/admin/security/runtime-alerts")
    public ResponseEntity<Map<String, Object>> listRuntimeAlerts(
            @RequestParam(required = false, defaultValue = "") String priority,
            @RequestParam(required = false, defaultValue = "") String status,
            @RequestParam(required = false, defaultValue = "") String namespace,
            @RequestParam(required = false, defaultValue = "") String query,
            @RequestParam(required = false, defaultValue = "100") int limit,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(securityPostureUseCase.listRuntimeAlerts(priority, status, namespace, query, limit));
    }

    @PostMapping("/api/v1/admin/security/runtime-alerts/{alertId}/acknowledge")
    public ResponseEntity<Map<String, Object>> acknowledgeRuntimeAlert(
            @PathVariable String alertId,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        try {
            return ResponseEntity.ok(securityPostureUseCase.acknowledgeRuntimeAlert(alertId, resolveActor(authentication)));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    @GetMapping("/api/v1/admin/security/policy-compliance")
    public ResponseEntity<Map<String, Object>> getClusterPolicyCompliance(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(securityPostureUseCase.getClusterPolicyCompliance());
    }

    @GetMapping("/api/v1/admin/security/cluster-addons")
    public ResponseEntity<Map<String, Object>> listClusterSecurityAddons(
            @RequestParam(required = false, defaultValue = "") String status,
            @RequestParam(required = false, defaultValue = "") String query,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(securityPostureUseCase.listClusterSecurityAddons(status, query));
    }

    @PostMapping("/api/v1/admin/security/cluster-addons/{clusterId}/dispatch")
    public ResponseEntity<Map<String, Object>> dispatchClusterSecurityInstall(
            @PathVariable String clusterId,
            @RequestBody(required = false) Map<String, Object> body,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Map<String, Object> safeBody = body == null ? Map.of() : body;
        boolean includeFalco = Boolean.TRUE.equals(safeBody.get("includeFalco"));
        return ResponseEntity.ok(securityPostureUseCase.dispatchClusterSecurityInstall(
                clusterId,
                str(safeBody.get("clusterName")),
                str(safeBody.get("clusterType")),
                str(safeBody.get("workspaceNamespace")),
                includeFalco,
                resolveActor(authentication)
        ));
    }

    @PostMapping("/api/v1/admin/security/cluster-addons/{clusterId}/mark-status")
    public ResponseEntity<Map<String, Object>> adminMarkInstallStatus(
            @PathVariable String clusterId,
            @RequestBody Map<String, Object> body,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        try {
            boolean success = Boolean.TRUE.equals(body.get("success"));
            return ResponseEntity.ok(securityPostureUseCase.reportAgentInstallResult(
                    clusterId, success, str(body.get("errorMessage")), toStringList(body.get("logs"))
            ));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/api/v1/security/cluster-addons/{clusterId}/agent-report")
    public ResponseEntity<Map<String, Object>> receiveAgentInstallCallback(
            @PathVariable String clusterId,
            @RequestHeader(value = "X-A8S-Runtime-Token", required = false) String providedToken,
            @RequestBody Map<String, Object> body
    ) {
        if (StringUtils.hasText(webhookToken) && !webhookToken.equals(providedToken)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Invalid webhook token"));
        }
        try {
            boolean success = Boolean.TRUE.equals(body.get("success"));
            return ResponseEntity.ok(securityPostureUseCase.reportAgentInstallResult(
                    clusterId, success, str(body.get("errorMessage")), toStringList(body.get("logs"))
            ));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    @PutMapping("/api/v1/admin/security/cluster-addons/{clusterId}/visibility")
    public ResponseEntity<Map<String, Object>> toggleClientVisibility(
            @PathVariable String clusterId,
            @RequestBody Map<String, Object> body,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        try {
            boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
            return ResponseEntity.ok(securityPostureUseCase.toggleClusterSecurityClientAccess(
                    clusterId, enabled, resolveActor(authentication)
            ));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ex.getMessage()));
        }
    }

    @DeleteMapping("/api/v1/admin/security/cluster-addons/{clusterId}")
    public ResponseEntity<Map<String, Object>> dispatchClusterSecurityUninstall(
            @PathVariable String clusterId,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        try {
            return ResponseEntity.ok(securityPostureUseCase.dispatchClusterSecurityUninstall(clusterId, resolveActor(authentication)));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    /** Removes the row from the list; uninstalling is the endpoint above. */
    @DeleteMapping("/api/v1/admin/security/cluster-addons/{clusterId}/record")
    public ResponseEntity<Map<String, Object>> deleteClusterSecurityRecord(
            @PathVariable String clusterId,
            @RequestParam(defaultValue = "false") boolean clusterGone,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        try {
            securityPostureUseCase.deleteClusterSecurityRecord(clusterId, clusterGone);
            return ResponseEntity.ok(Map.of("deleted", clusterId));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/api/v1/admin/security/cluster-addons/{clusterId}/decline")
    public ResponseEntity<Map<String, Object>> declineClusterSecurityRequest(
            @PathVariable String clusterId,
            @RequestBody Map<String, Object> body,
            Authentication authentication
    ) {
        if (authentication == null || !authentication.isAuthenticated() || !TenantSecurityUtils.isAdmin(authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        try {
            return ResponseEntity.ok(securityPostureUseCase.declineClusterSecurityRequest(
                    clusterId,
                    str(body.get("reason")),
                    resolveActor(authentication)
            ));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", ex.getMessage()));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/api/v1/security/cluster-addons/{clusterId}/agent-uninstall-report")
    public ResponseEntity<Map<String, Object>> receiveAgentUninstallCallback(
            @PathVariable String clusterId,
            @RequestHeader(value = "X-A8S-Runtime-Token", required = false) String providedToken,
            @RequestBody Map<String, Object> body
    ) {
        if (StringUtils.hasText(webhookToken) && !webhookToken.equals(providedToken)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Invalid webhook token"));
        }
        try {
            boolean success = Boolean.TRUE.equals(body.get("success"));
            return ResponseEntity.ok(securityPostureUseCase.reportAgentUninstallResult(
                    clusterId, success, str(body.get("errorMessage")), toStringList(body.get("logs"))
            ));
        } catch (NoSuchElementException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private java.util.List<String> toStringList(Object o) {
        if (!(o instanceof java.util.List<?> list)) return java.util.List.of();
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Object item : list) {
            if (item != null) out.add(String.valueOf(item));
        }
        return out;
    }

    private String resolveActor(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            String pref = jwt.getClaimAsString("preferred_username");
            if (pref != null && !pref.isBlank()) return pref;
            String email = jwt.getClaimAsString("email");
            if (email != null && !email.isBlank()) return email;
        }
        return authentication != null ? authentication.getName() : "admin";
    }
}

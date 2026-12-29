package co.istad.security.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.security.service.port.input.SecurityPostureUseCase;
import co.istad.security.service.port.input.SecurityReportUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Hexagonal Inbound REST Adapter for white-labeled Workspace Security Reports.
 * Enforces strict multi-tenant workspace ownership on every read and triage mutation.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/security-report")
@RequiredArgsConstructor
public class ProjectSecurityReportController {

    private final SecurityReportUseCase securityReportUseCase;
    private final SecurityPostureUseCase securityPostureUseCase;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;

    @GetMapping("/posture")
    public ResponseEntity<Map<String, Object>> getWorkspacePosture(
            @PathVariable UUID projectId,
            @RequestParam(required = false, defaultValue = "") String productName,
            @RequestParam(required = false, defaultValue = "") String fallbackProjectName,
            @RequestParam(required = false, defaultValue = "") String clusterId,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String wsNamespace = effectiveProduct.startsWith("Workspace - ")
                ? effectiveProduct.substring("Workspace - ".length()).trim()
                : effectiveProduct;
        String effectiveProject = resolveEffectiveFallback(productName, fallbackProjectName);
        // The state of somebody else's cluster is not theirs to see
        String ownCluster = workspaceOwnershipGuard.ownsCluster(clusterId, authentication) ? clusterId : "";
        return ResponseEntity.ok(securityPostureUseCase.getWorkspacePosture(wsNamespace, effectiveProject, ownCluster));
    }

    @PostMapping("/request-addon")
    public ResponseEntity<Map<String, Object>> requestClusterSecurityAddon(
            @PathVariable UUID projectId,
            @RequestBody(required = false) Map<String, Object> body,
            Authentication authentication
    ) {
        Map<String, Object> safeBody = body == null ? Map.of() : body;
        String productName = str(safeBody.get("productName"));
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        // Every customer knows the shared clusters, and a request also replaces who the cluster's row belongs to
        if (!workspaceOwnershipGuard.ownsCluster(str(safeBody.get("clusterId")), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "You can request security only for your own clusters."));
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String wsNamespace = effectiveProduct.startsWith("Workspace - ")
                ? effectiveProduct.substring("Workspace - ".length()).trim()
                : effectiveProduct;
        UUID callerId = TenantSecurityUtils.resolveCallerUserId(authentication);
        String requesterUserId = callerId != null ? callerId.toString() : "";
        String requesterEmail = "";
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            String email = jwt.getClaimAsString("email");
            if (email != null && !email.isBlank()) {
                requesterEmail = email.trim();
            }
        }
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(securityPostureUseCase.requestClusterSecurityAddon(
                    wsNamespace,
                    str(safeBody.get("clusterId")),
                    str(safeBody.get("clusterName")),
                    str(safeBody.get("clusterType")),
                    resolveActor(authentication),
                    requesterUserId,
                    requesterEmail
            ));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ex.getMessage()));
        }
    }

    @GetMapping("/overview")
    public ResponseEntity<Map<String, Object>> getOverview(
            @PathVariable UUID projectId,
            @RequestParam(required = false, defaultValue = "") String productName,
            @RequestParam(required = false, defaultValue = "") String fallbackProjectName,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.getOverview(effectiveProduct, effectiveFallback));
    }

    @GetMapping("/findings")
    public ResponseEntity<Map<String, Object>> searchFindings(
            @PathVariable UUID projectId,
            @RequestParam(required = false, defaultValue = "") String productName,
            @RequestParam(required = false, defaultValue = "") String fallbackProjectName,
            @RequestParam(required = false, defaultValue = "") String severity,
            @RequestParam(required = false, defaultValue = "") String status,
            @RequestParam(required = false, defaultValue = "") String service,
            @RequestParam(required = false, defaultValue = "") String version,
            @RequestParam(required = false) Boolean slaBreached,
            @RequestParam(required = false) Boolean hasFix,
            @RequestParam(required = false, defaultValue = "") String query,
            @RequestParam(required = false, defaultValue = "1") int page,
            @RequestParam(required = false, defaultValue = "25") int pageSize,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.searchFindings(
                effectiveProduct, effectiveFallback, severity, status, service, version, slaBreached, hasFix, query, page, pageSize
        ));
    }

    @GetMapping("/findings/{findingId}")
    public ResponseEntity<Map<String, Object>> getFindingDetail(
            @PathVariable UUID projectId,
            @PathVariable long findingId,
            @RequestParam(required = false, defaultValue = "") String productName,
            @RequestParam(required = false, defaultValue = "") String fallbackProjectName,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.getFindingDetail(effectiveProduct, effectiveFallback, findingId));
    }

    @GetMapping("/dependencies")
    public ResponseEntity<Map<String, Object>> getDependencies(
            @PathVariable UUID projectId,
            @RequestParam(required = false, defaultValue = "") String productName,
            @RequestParam(required = false, defaultValue = "") String fallbackProjectName,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.getDependencies(effectiveProduct, effectiveFallback));
    }

    @GetMapping("/scans")
    public ResponseEntity<Map<String, Object>> getScanHistory(
            @PathVariable UUID projectId,
            @RequestParam(required = false, defaultValue = "") String productName,
            @RequestParam(required = false, defaultValue = "") String fallbackProjectName,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.getScanHistory(effectiveProduct, effectiveFallback));
    }

    @GetMapping("/risk-acceptances")
    public ResponseEntity<Map<String, Object>> listRiskAcceptances(
            @PathVariable UUID projectId,
            @RequestParam(required = false, defaultValue = "") String productName,
            @RequestParam(required = false, defaultValue = "") String fallbackProjectName,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.listRiskAcceptances(effectiveProduct, effectiveFallback));
    }

    @PostMapping("/findings/{findingId}/triage")
    public ResponseEntity<Map<String, Object>> triageFinding(
            @PathVariable UUID projectId,
            @PathVariable long findingId,
            @RequestBody Map<String, Object> body,
            Authentication authentication
    ) {
        String productName = str(body.get("productName"));
        String fallbackProjectName = str(body.get("fallbackProjectName"));
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.triageFinding(
                effectiveProduct,
                effectiveFallback,
                findingId,
                str(body.get("action")),
                str(body.get("comment")),
                resolveActor(authentication)
        ));
    }

    @PostMapping("/findings/{findingId}/risk-accept")
    public ResponseEntity<Map<String, Object>> acceptRisk(
            @PathVariable UUID projectId,
            @PathVariable long findingId,
            @RequestBody Map<String, Object> body,
            Authentication authentication
    ) {
        String productName = str(body.get("productName"));
        String fallbackProjectName = str(body.get("fallbackProjectName"));
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        int expirationDays = 30;
        Object daysObj = body.get("expirationDays");
        if (daysObj instanceof Number n) {
            expirationDays = n.intValue();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.acceptRisk(
                effectiveProduct,
                effectiveFallback,
                findingId,
                str(body.get("justification")),
                expirationDays,
                resolveActor(authentication)
        ));
    }

    @PostMapping("/findings/{findingId}/notes")
    public ResponseEntity<Map<String, Object>> addNote(
            @PathVariable UUID projectId,
            @PathVariable long findingId,
            @RequestBody Map<String, Object> body,
            Authentication authentication
    ) {
        String productName = str(body.get("productName"));
        String fallbackProjectName = str(body.get("fallbackProjectName"));
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.addNote(
                effectiveProduct,
                effectiveFallback,
                findingId,
                str(body.get("text")),
                resolveActor(authentication)
        ));
    }

    @DeleteMapping
    public ResponseEntity<Map<String, Object>> deleteProjectSecurityReport(
            @PathVariable UUID projectId,
            @RequestParam(value = "productName", required = false) String productName,
            @RequestParam(value = "fallbackProjectName", required = false) String fallbackProjectName,
            Authentication authentication
    ) {
        if (!canAccessWorkspaceProduct(projectId, productName, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String effectiveProduct = resolveEffectiveProductName(productName, authentication);
        String effectiveFallback = resolveEffectiveFallback(productName, fallbackProjectName);
        return ResponseEntity.ok(securityReportUseCase.deleteProjectProduct(effectiveProduct, effectiveFallback));
    }

    private boolean canAccessWorkspaceProduct(UUID projectId, String productName, Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return false;
        }
        if (TenantSecurityUtils.isAdmin(authentication)) {
            return true;
        }
        if (productName == null || productName.isBlank()) {
            return true;
        }
        String lower = productName.trim().toLowerCase(Locale.ROOT);
        if (!lower.contains("ws-")) {
            return true;
        }
        UUID callerId = TenantSecurityUtils.resolveCallerUserId(authentication);
        if (callerId != null) {
            String shortId = callerId.toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
            if (lower.contains(shortId)) {
                return true;
            }
        }
        if (authentication.getPrincipal() instanceof Jwt jwt) {
            String pref = jwt.getClaimAsString("preferred_username");
            if (pref != null && !pref.isBlank()) {
                String slug = pref.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-");
                if (lower.contains("ws-" + slug + "-")) {
                    return true;
                }
            }
        }
        return false;
    }

    private String resolveEffectiveProductName(String requestedProductName, Authentication authentication) {
        if (requestedProductName != null && requestedProductName.toLowerCase(Locale.ROOT).contains("ws-")) {
            return requestedProductName.trim();
        }
        UUID callerId = TenantSecurityUtils.resolveCallerUserId(authentication);
        String shortId = callerId != null
                ? callerId.toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT)
                : "";
        String slug = "";
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            String pref = jwt.getClaimAsString("preferred_username");
            if (pref != null && !pref.isBlank()) {
                slug = pref.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "-").replaceAll("^-+|-+$", "");
            }
        }
        if (!slug.isBlank() && !shortId.isBlank()) {
            return "Workspace - ws-" + slug + "-" + shortId;
        }
        if (!shortId.isBlank()) {
            return "ws-user-" + shortId;
        }
        return requestedProductName == null ? "" : requestedProductName.trim();
    }

    private String resolveEffectiveFallback(String requestedProductName, String fallbackProjectName) {
        if (fallbackProjectName != null && !fallbackProjectName.isBlank()) {
            return fallbackProjectName.trim();
        }
        return requestedProductName == null ? "" : requestedProductName.trim();
    }

    private String resolveActor(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            String pref = jwt.getClaimAsString("preferred_username");
            if (pref != null && !pref.isBlank()) return pref;
            String email = jwt.getClaimAsString("email");
            if (email != null && !email.isBlank()) return email;
        }
        return authentication != null ? authentication.getName() : "user";
    }

    private String str(Object val) {
        return val == null ? "" : String.valueOf(val).trim();
    }
}

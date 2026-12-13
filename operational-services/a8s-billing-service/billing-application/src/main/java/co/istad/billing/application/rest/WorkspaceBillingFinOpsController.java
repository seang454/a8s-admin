package co.istad.billing.application.rest;

import co.istad.billing.service.port.input.WorkspaceBillingFinOpsUseCase;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.*;

/**
 * Exposes the Pricing, Workspace Entitlements, Bakong KHQR Payment, and Education Plan APIs
 * consumed by a8s-frontend's Pricing & Upgrade pages.
 */
@RestController
@RequiredArgsConstructor
public class WorkspaceBillingFinOpsController {

    private final WorkspaceBillingFinOpsUseCase finOpsUseCase;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @GetMapping("/api/v1/workspaces/quota-pricing")
    public ResponseEntity<Map<String, Object>> getQuotaPricing() {
        return ResponseEntity.ok(finOpsUseCase.getQuotaPricing());
    }

    @GetMapping("/api/v1/workspaces/entitlements")
    public ResponseEntity<Map<String, Object>> getEntitlements(Principal principal) {
        UUID userUuid = resolveUserUuid(principal);
        return ResponseEntity.ok(finOpsUseCase.getEntitlements(userUuid));
    }

    @PostMapping(value = "/api/v1/workspaces/quota-requests", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> submitQuotaRequestMultipart(
            Principal principal,
            MultipartHttpServletRequest multipartRequest
    ) {
        try {
            UUID userUuid = resolveUserUuid(principal);
            String requestJson = null;
            MultipartFile requestPart = multipartRequest.getFile("request");
            if (requestPart != null && !requestPart.isEmpty()) {
                requestJson = new String(requestPart.getBytes(), StandardCharsets.UTF_8);
            } else {
                requestJson = multipartRequest.getParameter("request");
            }
            if (requestJson == null || requestJson.isBlank()) {
                return ResponseEntity.badRequest().body(Map.of("message", "Missing 'request' multipart field"));
            }
            Map<String, Object> body = objectMapper.readValue(requestJson, new TypeReference<>() {});
            List<MultipartFile> attachments = multipartRequest.getFiles("attachments");
            List<String> fileNames = attachments == null
                    ? List.of()
                    : attachments.stream()
                            .map(MultipartFile::getOriginalFilename)
                            .filter(Objects::nonNull)
                            .toList();
            return ResponseEntity.ok(finOpsUseCase.submitQuotaRequest(userUuid, body, fileNames));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", ex.getMessage()));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", "Invalid quota request payload: " + ex.getMessage()));
        }
    }

    @PostMapping(value = "/api/v1/workspaces/quota-requests", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> submitQuotaRequestJson(
            Principal principal,
            @RequestBody Map<String, Object> body
    ) {
        try {
            UUID userUuid = resolveUserUuid(principal);
            return ResponseEntity.ok(finOpsUseCase.submitQuotaRequest(userUuid, body, List.of()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", ex.getMessage()));
        }
    }

    @GetMapping("/api/v1/workspaces/quota-requests/payment-status")
    public ResponseEntity<Map<String, Object>> checkPaymentStatus(
            Principal principal,
            @RequestParam("md5") String md5
    ) {
        UUID userUuid = resolveUserUuid(principal);
        return ResponseEntity.ok(finOpsUseCase.checkPaymentStatus(userUuid, md5));
    }

    @GetMapping("/api/v1/billing/education-requests")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<List<WorkspaceBillingFinOpsUseCase.PendingEducationRequest>> listEducationRequests() {
        return ResponseEntity.ok(finOpsUseCase.listEducationRequests());
    }

    @PostMapping("/api/v1/billing/education-requests/{requestId}/approve")
    @PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
    public ResponseEntity<Map<String, Object>> approveEducationRequest(@PathVariable String requestId) {
        try {
            return ResponseEntity.ok(finOpsUseCase.approveEducationRequest(requestId));
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", ex.getMessage()));
        }
    }

    @PostMapping("/api/v1/billing/cluster-orders/khqr")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Map<String, Object>> createClusterOrderKhqr(
            Principal principal,
            @RequestBody Map<String, Object> body
    ) {
        try {
            UUID userUuid = resolveUserUuid(principal);
            return ResponseEntity.ok(finOpsUseCase.createClusterOrderKhqr(userUuid, body != null ? body : Map.of()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", ex.getMessage()));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", "Invalid cluster order payload: " + ex.getMessage()));
        }
    }

    @GetMapping("/api/v1/billing/cluster-orders/payment-status")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Map<String, Object>> checkClusterOrderPaymentStatus(
            Principal principal,
            @RequestParam("md5") String md5
    ) {
        UUID userUuid = resolveUserUuid(principal);
        return ResponseEntity.ok(finOpsUseCase.checkClusterOrderPaymentStatus(userUuid, md5));
    }

    @PostMapping("/api/v1/billing/cluster-orders/compensate-refund")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Map<String, Object>> compensateClusterOrderRefund(
            Principal principal,
            @RequestBody Map<String, Object> body
    ) {
        UUID userUuid = resolveUserUuid(principal);
        String md5 = body != null && body.get("md5") != null ? String.valueOf(body.get("md5")) : "";
        String reason = body != null && body.get("reason") != null ? String.valueOf(body.get("reason")) : "Cluster provisioning failed";
        return ResponseEntity.ok(finOpsUseCase.compensateClusterOrderFailure(userUuid, md5, reason));
    }

    private UUID resolveUserUuid(Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            return UUID.nameUUIDFromBytes("anonymous-user".getBytes(StandardCharsets.UTF_8));
        }
        try {
            return UUID.fromString(principal.getName().trim());
        } catch (IllegalArgumentException ex) {
            return UUID.nameUUIDFromBytes(principal.getName().trim().getBytes(StandardCharsets.UTF_8));
        }
    }
}

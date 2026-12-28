package co.istad.dns.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dns.application.dto.CreateDnsRecordRequest;
import co.istad.dns.application.dto.DnsRecordResponse;
import co.istad.dns.domain.aggregate.DnsRecordAggregate;
import co.istad.dns.domain.enums.DnsRecordType;
import co.istad.dns.service.DnsRecordApplicationServiceImpl;
import co.istad.dns.service.port.input.CreateDnsRecordUseCase;
import co.istad.dns.service.port.input.GetDnsRecordUseCase;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/dns-records")
@RequiredArgsConstructor
public class DnsRecordController {

    private final CreateDnsRecordUseCase createDnsRecordUseCase;
    private final GetDnsRecordUseCase getDnsRecordUseCase;
    private final DnsRecordApplicationServiceImpl dnsRecordService;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;
    private final PlanEntitlementGuard planEntitlementGuard;

    @PostMapping
    public ResponseEntity<?> createDnsRecord(
            @Valid @RequestBody CreateDnsRecordRequest request,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessWorkspace(request.workspaceId(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        int maxCustomDomains = planEntitlementGuard.getLimit(authentication, "maxCustomDomains", 0);
        if (maxCustomDomains >= 0) {
            int currentCount = getDnsRecordUseCase.getDnsRecordsByWorkspaceId(request.workspaceId()).size();
            if (currentCount >= maxCustomDomains) {
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(Map.of(
                        "message", maxCustomDomains == 0
                                ? "Custom domains are not available on the Free plan. Upgrade to Education or higher."
                                : "Custom domain limit reached for your plan (" + maxCustomDomains + "). Upgrade to add more domains.",
                        "maxCustomDomains", maxCustomDomains
                ));
            }
        }
        CreateDnsRecordUseCase.CreateDnsRecordCommand cmd = new CreateDnsRecordUseCase.CreateDnsRecordCommand(
                request.workspaceId(),
                request.clusterId(),
                request.hostname(),
                request.type(),
                request.targetValue(),
                request.ttl(),
                request.proxied()
        );
        DnsRecordAggregate created = createDnsRecordUseCase.createDnsRecord(cmd);
        return ResponseEntity.status(HttpStatus.CREATED).body(DnsRecordResponse.fromDomain(created));
    }

    @GetMapping("/{id}")
    public ResponseEntity<DnsRecordResponse> getDnsRecord(@PathVariable UUID id, Authentication authentication) {
        return getDnsRecordUseCase.getDnsRecordById(id)
                .map(record -> {
                    if (!workspaceOwnershipGuard.canAccessWorkspace(record.getWorkspaceId(), authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<DnsRecordResponse>build();
                    }
                    return ResponseEntity.ok(DnsRecordResponse.fromDomain(record));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/workspace/{workspaceId}")
    public ResponseEntity<List<DnsRecordResponse>> getByWorkspaceId(
            @PathVariable UUID workspaceId,
            Authentication authentication
    ) {
        if (!workspaceOwnershipGuard.canAccessWorkspace(workspaceId, authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        List<DnsRecordResponse> list = getDnsRecordUseCase.getDnsRecordsByWorkspaceId(workspaceId)
                .stream()
                .map(DnsRecordResponse::fromDomain)
                .toList();
        return ResponseEntity.ok(list);
    }

    @PostMapping("/cluster-wildcard")
    public ResponseEntity<?> upsertClusterWildcard(@RequestBody Map<String, Object> body) {
        UUID workspaceId = parseUuid(body.get("workspaceId"));
        UUID clusterId = parseUuid(body.get("clusterId"));
        String clusterDomain = body.get("clusterDomain") != null ? String.valueOf(body.get("clusterDomain")).trim() : "";
        String targetIp = body.get("targetIp") != null ? String.valueOf(body.get("targetIp")).trim() : "";
        if (workspaceId == null || clusterId == null || clusterDomain.isBlank() || targetIp.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "workspaceId, clusterId, clusterDomain, and targetIp are required."));
        }
        String wildcardHost = clusterDomain.startsWith("*.") ? clusterDomain : "*." + clusterDomain;
        try {
            DnsRecordAggregate saved = createDnsRecordUseCase.createDnsRecord(
                    new CreateDnsRecordUseCase.CreateDnsRecordCommand(
                            workspaceId,
                            clusterId,
                            wildcardHost,
                            DnsRecordType.A,
                            targetIp,
                            1,
                            false
                    )
            );
            return ResponseEntity.status(HttpStatus.CREATED).body(DnsRecordResponse.fromDomain(saved));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", ex.getMessage()));
        }
    }

    @DeleteMapping("/cluster/{clusterId}")
    public ResponseEntity<Map<String, Object>> deleteByClusterId(@PathVariable UUID clusterId) {
        int deleted = dnsRecordService.deleteRecordsByClusterId(clusterId);
        return ResponseEntity.ok(Map.of("clusterId", clusterId.toString(), "deletedCount", deleted));
    }

    private static UUID parseUuid(Object raw) {
        if (raw == null) return null;
        try {
            return UUID.fromString(String.valueOf(raw).trim());
        } catch (Exception ex) {
            return null;
        }
    }
}

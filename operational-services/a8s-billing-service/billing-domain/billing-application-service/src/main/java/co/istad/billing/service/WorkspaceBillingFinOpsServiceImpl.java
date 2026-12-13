package co.istad.billing.service;

import co.istad.billing.domain.aggregate.BillingAccountAggregate;
import co.istad.billing.domain.command.CreateBillingAccountCommand;
import co.istad.billing.domain.command.UpgradeSubscriptionPlanCommand;
import co.istad.billing.service.port.input.WorkspaceBillingFinOpsUseCase;
import co.istad.billing.service.port.output.BakongKhqrPort;
import co.istad.billing.service.port.output.BillingAccountRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.axonframework.commandhandling.gateway.CommandGateway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Application Service implementing WorkspaceBillingFinOpsUseCase.
 * Calls Output Ports (BakongKhqrPort, BillingAccountRepositoryPort) and dispatches
 * plan upgrades through Axon CommandGateway for Event Sourcing + Kafka broadcast.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkspaceBillingFinOpsServiceImpl implements WorkspaceBillingFinOpsUseCase {

    private final BillingAccountRepositoryPort billingAccountRepositoryPort;
    private final CommandGateway commandGateway;
    private final BakongKhqrPort bakongKhqrPort;

    @Value("${bakong.test-mode:false}")
    private boolean testMode;

    @Value("${bakong.test-price:0.01}")
    private double testPrice;

    private final Map<String, PendingQuotaRequest> pendingKhqrRequests = new ConcurrentHashMap<>();
    private final Map<String, PendingClusterOrder> pendingClusterOrders = new ConcurrentHashMap<>();
    private final Map<UUID, BigDecimal> refundedClusterCredits = new ConcurrentHashMap<>();
    private final Map<String, PendingEducationRequest> pendingEducationRequests = new ConcurrentHashMap<>();

    @Override
    public Map<String, Object> getQuotaPricing() {
        Map<String, Object> pricing = new LinkedHashMap<>();
        pricing.put("currency", "USD");
        pricing.put("testMode", testMode);
        pricing.put("testPrice", testPrice);
        pricing.put("plusPrice", 21.0);
        pricing.put("proPrice", 29.0);
        pricing.put("premiumBasePrice", 49.0);
        pricing.put("premiumIncludedStorageGi", 100);
        pricing.put("cpuPricePerCore", 1.5);
        pricing.put("memoryPricePerGi", 1.0);
        pricing.put("storagePricePerGi", 0.2);
        pricing.put("plans", List.of(
                buildPlanCatalogItem("FREE", "Free", 0, "4", "4Gi", "15Gi"),
                buildPlanCatalogItem("EDUCATION", "Education", 0, "6", "6Gi", "30Gi"),
                buildPlanCatalogItem("PLUS", "Plus", 21, "6", "6Gi", "30Gi"),
                buildPlanCatalogItem("PRO", "Pro", 29, "8", "8Gi", "50Gi"),
                buildPlanCatalogItem("PREMIUM", "Premium", 49, "8", "8Gi", "100Gi")
        ));
        return pricing;
    }

    @Override
    public Map<String, Object> getEntitlements(UUID userUuid) {
        Optional<BillingAccountAggregate> accountOpt = billingAccountRepositoryPort.findByUserUuid(userUuid);
        String tier = accountOpt.map(BillingAccountAggregate::getTierName)
                .map(this::normalizeTier)
                .orElse("FREE");
        String status = "FREE".equals(tier) ? "FREE" : accountOpt.map(BillingAccountAggregate::getStatus).orElse("ACTIVE");
        String currentPeriodEnd = "FREE".equals(tier)
                ? null
                : accountOpt.map(BillingAccountAggregate::getUpdatedAt)
                        .orElse(Instant.now())
                        .plus(30, ChronoUnit.DAYS)
                        .toString();

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("planTier", tier);
        response.put("subscriptionStatus", status);
        response.put("currentPeriodEnd", currentPeriodEnd);
        response.put("features", featuresForTier(tier));
        response.put("limits", limitsForTier(tier));
        return response;
    }

    @Override
    public Map<String, Object> submitQuotaRequest(
            UUID userUuid,
            Map<String, Object> req,
            List<String> attachmentNames
    ) {
        String requestId = UUID.randomUUID().toString();
        String rawPlan = asString(req.get("planName"));
        String reason = asString(req.get("reason"));
        boolean isPaid = asBoolean(req.get("isPaid"), false);
        String requestedCpu = asString(req.get("requestedCpu"));
        String requestedMemory = asString(req.get("requestedMemory"));
        String requestedStorage = asString(req.get("requestedStorage"));

        if (!isPaid && "FREE".equalsIgnoreCase(rawPlan)) {
            applyPlanUpgrade(userUuid, "FREE", null);
            return Map.of(
                    "requestId", requestId,
                    "status", "APPROVED",
                    "planTier", "FREE",
                    "message", "Workspace plan updated to FREE."
            );
        }

        if (!isPaid) {
            PendingEducationRequest eduReq = new PendingEducationRequest(
                    requestId,
                    userUuid,
                    reason != null ? reason : "Education Plan Request",
                    requestedCpu,
                    requestedMemory,
                    requestedStorage,
                    attachmentNames != null ? attachmentNames : List.of(),
                    "PENDING_REVIEW",
                    Instant.now().toString()
            );
            pendingEducationRequests.put(requestId, eduReq);
            log.info("Queued Education Plan request {} for user {}", requestId, userUuid);
            return Map.of(
                    "requestId", requestId,
                    "status", "PENDING_REVIEW",
                    "planTier", "EDUCATION",
                    "message", "Education plan request submitted for admin approval."
            );
        }

        String targetTier = normalizeTier(rawPlan);
        BigDecimal amount = calculatePlanAmount(targetTier, requestedStorage);
        String billNumber = "A8S-" + requestId.substring(0, 8).toUpperCase(Locale.ROOT);
        String description = "A8S " + targetTier + " Plan Upgrade";

        BakongKhqrPort.KhqrGenerationResult khqr = bakongKhqrPort.generateKhqr(amount, "USD", billNumber, description);
        PendingQuotaRequest pending = new PendingQuotaRequest(
                requestId,
                userUuid,
                targetTier,
                khqr.md5(),
                khqr.qrString(),
                amount,
                "PENDING",
                false,
                Instant.now()
        );
        pendingKhqrRequests.put(khqr.md5(), pending);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("requestId", requestId);
        result.put("status", "PENDING_PAYMENT");
        result.put("planTier", targetTier);
        result.put("qrString", khqr.qrString());
        result.put("md5", khqr.md5());
        result.put("amount", amount);
        result.put("currency", "USD");
        return result;
    }

    @Override
    public Map<String, Object> checkPaymentStatus(UUID userUuid, String md5) {
        PendingQuotaRequest pending = pendingKhqrRequests.get(md5);
        if (pending != null && pending.upgraded()) {
            return Map.of("md5", md5, "status", "PAID", "planTier", pending.targetTier());
        }

        BakongKhqrPort.KhqrPaymentStatus paymentStatus = bakongKhqrPort.checkPaymentStatus(md5);
        if ("PAID".equalsIgnoreCase(paymentStatus.status())) {
            synchronized (this) {
                PendingQuotaRequest current = pendingKhqrRequests.get(md5);
                if (current != null && !current.upgraded()) {
                    applyPlanUpgrade(current.userUuid(), current.targetTier(), paymentStatus.transactionHash());
                    pendingKhqrRequests.put(md5, current.markPaid());
                    log.info("KHQR payment confirmed (md5={}) -> upgraded user {} to {}",
                            md5, current.userUuid(), current.targetTier());
                } else if (current == null && userUuid != null) {
                    applyPlanUpgrade(userUuid, "PRO", paymentStatus.transactionHash());
                }
            }
            return Map.of(
                    "md5", md5,
                    "status", "PAID",
                    "planTier", pending != null ? pending.targetTier() : "PRO"
            );
        }

        return Map.of(
                "md5", md5,
                "status", paymentStatus.status(),
                "planTier", pending != null ? pending.targetTier() : "FREE"
        );
    }

    @Override
    public List<PendingEducationRequest> listEducationRequests() {
        return new ArrayList<>(pendingEducationRequests.values());
    }

    @Override
    public Map<String, Object> approveEducationRequest(String requestId) {
        PendingEducationRequest req = pendingEducationRequests.get(requestId);
        if (req == null) {
            throw new IllegalArgumentException("Education request not found: " + requestId);
        }
        applyPlanUpgrade(req.userUuid(), "EDUCATION", "EDU-" + requestId.substring(0, 8));
        pendingEducationRequests.put(requestId, new PendingEducationRequest(
                req.requestId(), req.userUuid(), req.reason(),
                req.requestedCpu(), req.requestedMemory(), req.requestedStorage(),
                req.attachments(), "APPROVED", req.submittedAt()
        ));
        return Map.of("requestId", requestId, "status", "APPROVED", "planTier", "EDUCATION");
    }

    @Override
    public Map<String, Object> createClusterOrderKhqr(UUID userUuid, Map<String, Object> req) {
        UUID orderId = UUID.randomUUID();
        String clusterName = asString(req.get("clusterName"));
        if (clusterName == null) clusterName = "dedicated-k8s";
        String billingCycle = asString(req.get("billingCycle"));
        if (billingCycle == null) billingCycle = "HOURLY";

        BigDecimal requestedAmount = parseBigDecimal(req.get("amountUsd"), new BigDecimal("1.00"));
        if (requestedAmount.compareTo(new BigDecimal("0.01")) < 0) {
            requestedAmount = new BigDecimal("0.01");
        }
        BigDecimal chargeAmount = testMode ? BigDecimal.valueOf(testPrice) : requestedAmount;
        String billNumber = "A8SK8S-" + orderId.toString().substring(0, 8).toUpperCase(Locale.ROOT);
        String description = "A8S Dedicated Cluster: " + clusterName + " (" + billingCycle + ")";

        BakongKhqrPort.KhqrGenerationResult khqr = bakongKhqrPort.generateKhqr(chargeAmount, "USD", billNumber, description);
        PendingClusterOrder order = new PendingClusterOrder(
                orderId,
                userUuid,
                clusterName,
                billingCycle,
                khqr.md5(),
                khqr.qrString(),
                chargeAmount,
                false,
                Instant.now()
        );
        pendingClusterOrders.put(khqr.md5(), order);
        log.info("Generated Bakong KHQR for dedicated cluster order {} (cluster={}, amount=${}, md5={})",
                orderId, clusterName, chargeAmount, khqr.md5());

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("orderId", orderId.toString());
        res.put("clusterName", clusterName);
        res.put("billingCycle", billingCycle);
        res.put("status", "PENDING_PAYMENT");
        res.put("qrString", khqr.qrString());
        res.put("md5", khqr.md5());
        res.put("amount", chargeAmount);
        res.put("currency", "USD");
        res.put("testMode", testMode);
        return res;
    }

    @Override
    public Map<String, Object> checkClusterOrderPaymentStatus(UUID userUuid, String md5) {
        PendingClusterOrder order = pendingClusterOrders.get(md5);
        if (order != null && order.paid()) {
            return Map.of(
                    "orderId", order.orderId().toString(),
                    "clusterName", order.clusterName(),
                    "md5", md5,
                    "status", "PAID",
                    "amount", order.amount()
            );
        }

        BakongKhqrPort.KhqrPaymentStatus paymentStatus = bakongKhqrPort.checkPaymentStatus(md5);
        if ("PAID".equalsIgnoreCase(paymentStatus.status())) {
            synchronized (this) {
                PendingClusterOrder current = pendingClusterOrders.get(md5);
                if (current != null && !current.paid()) {
                    pendingClusterOrders.put(md5, current.markPaid());
                    order = pendingClusterOrders.get(md5);
                    log.info("Dedicated cluster order {} PAID via Bakong KHQR (md5={}, tx={})",
                            current.orderId(), md5, paymentStatus.transactionHash());
                }
            }
            Map<String, Object> paidRes = new LinkedHashMap<>();
            paidRes.put("orderId", order != null ? order.orderId().toString() : UUID.randomUUID().toString());
            paidRes.put("clusterName", order != null ? order.clusterName() : "");
            paidRes.put("md5", md5);
            paidRes.put("status", "PAID");
            paidRes.put("amount", order != null ? order.amount() : BigDecimal.ZERO);
            return paidRes;
        }

        Map<String, Object> pendingRes = new LinkedHashMap<>();
        pendingRes.put("orderId", order != null ? order.orderId().toString() : "");
        pendingRes.put("clusterName", order != null ? order.clusterName() : "");
        pendingRes.put("md5", md5);
        pendingRes.put("status", paymentStatus.status());
        pendingRes.put("amount", order != null ? order.amount() : BigDecimal.ZERO);
        return pendingRes;
    }

    private void applyPlanUpgrade(UUID userUuid, String targetTier, String paymentRef) {
        BillingAccountAggregate account = billingAccountRepositoryPort.findByUserUuid(userUuid).orElse(null);
        if (account == null) {
            commandGateway.sendAndWait(new CreateBillingAccountCommand(
                    UUID.randomUUID(),
                    userUuid,
                    userUuid,
                    targetTier
            ));
            return;
        }
        commandGateway.sendAndWait(new UpgradeSubscriptionPlanCommand(
                account.getId(),
                targetTier,
                paymentRef
        ));
    }

    private BigDecimal calculatePlanAmount(String tier, String requestedStorage) {
        if (testMode && testPrice > 0) {
            return BigDecimal.valueOf(testPrice);
        }
        return switch (tier) {
            case "PLUS" -> BigDecimal.valueOf(21.00);
            case "PRO" -> BigDecimal.valueOf(29.00);
            case "PREMIUM" -> {
                int storageGi = parseGi(requestedStorage, 100);
                int extraGi = Math.max(0, storageGi - 100);
                yield BigDecimal.valueOf(49.00 + (extraGi * 0.20));
            }
            default -> BigDecimal.ZERO;
        };
    }

    private int parseGi(String raw, int fallback) {
        if (!StringUtils.hasText(raw)) return fallback;
        String digits = raw.replaceAll("[^0-9]", "");
        try {
            return digits.isEmpty() ? fallback : Integer.parseInt(digits);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private String normalizeTier(String raw) {
        if (!StringUtils.hasText(raw)) return "FREE";
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "EDUCATION", "EDU" -> "EDUCATION";
            case "PLUS" -> "PLUS";
            case "PRO" -> "PRO";
            case "PREMIUM", "ENTERPRISE" -> "PREMIUM";
            default -> "FREE";
        };
    }

    private Map<String, Object> buildPlanCatalogItem(
            String tier,
            String name,
            int priceMonthly,
            String cpu,
            String memory,
            String storage
    ) {
        Map<String, Object> limits = limitsForTier(tier);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("tier", tier);
        item.put("name", name);
        item.put("priceMonthly", priceMonthly);
        item.put("cpu", cpu);
        item.put("memory", memory);
        item.put("storage", storage);
        item.put("maxClusters", limits.get("maxClusters"));
        item.put("maxProjects", limits.get("maxProjects"));
        item.put("teamMembers", limits.get("teamMembers"));
        item.put("allowedDeployments", limits.get("allowedDeployments"));
        item.put("limits", limits);
        item.put("features", featuresForTier(tier));
        return item;
    }

    private Map<String, Boolean> featuresForTier(String tier) {
        int rank = tierRank(tier);
        Map<String, Boolean> features = new LinkedHashMap<>();
        features.put("MONOLITHIC_DEPLOYMENT", true);
        features.put("SINGLE_DATABASE_BASIC", rank >= 1);   // EDUCATION, PLUS, PRO, PREMIUM
        features.put("AUTOMATED_BACKUP", rank >= 1);        // EDUCATION, PLUS, PRO, PREMIUM
        features.put("MICROSERVICE_ROUTING", rank >= 3);    // PRO, PREMIUM
        features.put("DATABASE_CLUSTER", rank >= 4);        // PREMIUM only (HA DB Cluster)
        features.put("MULTI_DOMAIN_ROUTING", rank >= 1);    // Custom domains: EDU(1), PLUS(3), PRO(10), PREMIUM(unlimited)
        features.put("AUTOMATED_ALERTING", true);           // Bounded by maxAlertRules (1/5/5/25/unlimited)
        features.put("ADVANCED_ANALYTICS", rank >= 3);      // PRO, PREMIUM
        features.put("CUSTOM_STORAGE", rank >= 4);          // PREMIUM
        features.put("PRIORITY_SUPPORT", rank >= 3);        // PRO, PREMIUM
        features.put("DEDICATED_ACCOUNT_MANAGER", rank >= 4); // PREMIUM
        return features;
    }

    private Map<String, Object> limitsForTier(String tier) {
        Map<String, Object> limits = new LinkedHashMap<>();
        switch (tier) {
            case "EDUCATION" -> {
                limits.put("allowedDeployments", List.of("MONOLITHIC", "DATABASE"));
                limits.put("maxClusters", 2);
                limits.put("maxProjects", 5);
                limits.put("teamMembers", 3);
                limits.put("maxCustomDomains", 1);
                limits.put("backupRetentionDays", 7);
                limits.put("securityScansPerMonth", -1);
                limits.put("autoSecurityScan", true);
                limits.put("cveReports", false);
                limits.put("logRetentionDays", 7);
                limits.put("maxAlertRules", 5);
                limits.put("aiCopilotPromptsPerDay", 50);
            }
            case "PLUS" -> {
                limits.put("allowedDeployments", List.of("MONOLITHIC", "DATABASE"));
                limits.put("maxClusters", 3);
                limits.put("maxProjects", 15);
                limits.put("teamMembers", 5);
                limits.put("maxCustomDomains", 3);
                limits.put("backupRetentionDays", 7);
                limits.put("securityScansPerMonth", -1);
                limits.put("autoSecurityScan", true);
                limits.put("cveReports", false);
                limits.put("logRetentionDays", 7);
                limits.put("maxAlertRules", 5);
                limits.put("aiCopilotPromptsPerDay", 50);
            }
            case "PRO" -> {
                limits.put("allowedDeployments", List.of("MONOLITHIC", "DATABASE", "MICROSERVICE"));
                limits.put("maxClusters", 10);
                limits.put("maxProjects", -1);
                limits.put("teamMembers", 20);
                limits.put("maxCustomDomains", 10);
                limits.put("backupRetentionDays", 30);
                limits.put("securityScansPerMonth", -1);
                limits.put("autoSecurityScan", true);
                limits.put("cveReports", true);
                limits.put("logRetentionDays", 30);
                limits.put("maxAlertRules", 25);
                limits.put("aiCopilotPromptsPerDay", 200);
            }
            case "PREMIUM" -> {
                limits.put("allowedDeployments", List.of("MONOLITHIC", "DATABASE", "MICROSERVICE", "DATABASE_CLUSTER"));
                limits.put("maxClusters", -1);
                limits.put("maxProjects", -1);
                limits.put("teamMembers", -1);
                limits.put("maxCustomDomains", -1);
                limits.put("backupRetentionDays", 90);
                limits.put("securityScansPerMonth", -1);
                limits.put("autoSecurityScan", true);
                limits.put("cveReports", true);
                limits.put("logRetentionDays", 90);
                limits.put("maxAlertRules", -1);
                limits.put("aiCopilotPromptsPerDay", -1);
            }
            default -> {
                // FREE
                limits.put("allowedDeployments", List.of("MONOLITHIC"));
                limits.put("maxClusters", 1);
                limits.put("maxProjects", 3);
                limits.put("teamMembers", 1);
                limits.put("maxCustomDomains", 0);
                limits.put("backupRetentionDays", 0);
                limits.put("securityScansPerMonth", 5);
                limits.put("autoSecurityScan", false);
                limits.put("cveReports", false);
                limits.put("logRetentionDays", 1);
                limits.put("maxAlertRules", 1);
                limits.put("aiCopilotPromptsPerDay", 10);
            }
        }
        return limits;
    }

    private int tierRank(String tier) {
        return switch (tier) {
            case "EDUCATION" -> 1;
            case "PLUS" -> 2;
            case "PRO" -> 3;
            case "PREMIUM" -> 4;
            default -> 0;
        };
    }

    private String asString(Object value) {
        return value instanceof String s && !s.isBlank() ? s.trim() : null;
    }

    private boolean asBoolean(Object value, boolean fallback) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) return Boolean.parseBoolean(s.trim());
        return fallback;
    }

    private BigDecimal parseBigDecimal(Object value, BigDecimal fallback) {
        if (value == null) return fallback;
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (Exception ex) {
            return fallback;
        }
    }

    @Override
    public Map<String, Object> compensateClusterOrderFailure(UUID userUuid, String md5, String reason) {
        if (md5 == null || md5.isBlank()) {
            return Map.of("compensated", false, "message", "md5 is required for cluster order refund compensation.");
        }
        PendingClusterOrder order = pendingClusterOrders.remove(md5.trim());
        if (order == null || !order.paid()) {
            return Map.of(
                    "compensated", false,
                    "md5", md5.trim(),
                    "message", "No paid cluster order found for refund compensation."
            );
        }
        UUID creditOwner = order.userUuid() != null ? order.userUuid() : userUuid;
        BigDecimal creditAmount = order.amount() != null ? order.amount() : BigDecimal.ZERO;
        BigDecimal totalCredit = refundedClusterCredits.merge(creditOwner, creditAmount, BigDecimal::add);
        log.warn("Saga billing compensation: credited ${} to user {} for failed cluster '{}' (reason: {})",
                creditAmount, creditOwner, order.clusterName(), reason);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("compensated", true);
        response.put("status", "REFUND_CREDITED");
        response.put("orderId", order.orderId().toString());
        response.put("clusterName", order.clusterName());
        response.put("creditedAmount", creditAmount);
        response.put("availableCreditBalance", totalCredit);
        response.put("reason", reason != null ? reason : "Cluster provisioning failed");
        return response;
    }

    private record PendingClusterOrder(
            UUID orderId,
            UUID userUuid,
            String clusterName,
            String billingCycle,
            String md5,
            String qrString,
            BigDecimal amount,
            boolean paid,
            Instant createdAt
    ) {
        PendingClusterOrder markPaid() {
            return new PendingClusterOrder(orderId, userUuid, clusterName, billingCycle, md5, qrString, amount, true, createdAt);
        }
    }

    private record PendingQuotaRequest(
            String requestId,
            UUID userUuid,
            String targetTier,
            String md5,
            String qrString,
            BigDecimal amount,
            String status,
            boolean upgraded,
            Instant createdAt
    ) {
        PendingQuotaRequest markPaid() {
            return new PendingQuotaRequest(requestId, userUuid, targetTier, md5, qrString, amount, "PAID", true, createdAt);
        }
    }
}

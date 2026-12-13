package co.istad.billing.service.port.input;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Input Port for Pricing, Workspace Entitlements, Bakong KHQR Quota Requests, and Education Plan Approvals.
 */
public interface WorkspaceBillingFinOpsUseCase {

    Map<String, Object> getQuotaPricing();

    Map<String, Object> getEntitlements(UUID userUuid);

    Map<String, Object> submitQuotaRequest(UUID userUuid, Map<String, Object> req, List<String> attachmentNames);

    Map<String, Object> checkPaymentStatus(UUID userUuid, String md5);

    List<PendingEducationRequest> listEducationRequests();

    Map<String, Object> approveEducationRequest(String requestId);

    Map<String, Object> createClusterOrderKhqr(UUID userUuid, Map<String, Object> req);

    Map<String, Object> checkClusterOrderPaymentStatus(UUID userUuid, String md5);

    Map<String, Object> compensateClusterOrderFailure(UUID userUuid, String md5, String reason);

    record PendingEducationRequest(
            String requestId,
            UUID userUuid,
            String reason,
            String requestedCpu,
            String requestedMemory,
            String requestedStorage,
            List<String> attachments,
            String status,
            String submittedAt
    ) {}
}

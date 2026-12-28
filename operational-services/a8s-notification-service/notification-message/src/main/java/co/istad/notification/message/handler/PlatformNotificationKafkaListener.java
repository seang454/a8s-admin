package co.istad.notification.message.handler;

import co.istad.a8scommonevents.A8sEvent;
import co.istad.a8scommonevents.A8sKafkaTopics;
import co.istad.notification.domain.enums.NotificationTone;
import co.istad.notification.domain.enums.NotificationType;
import co.istad.notification.service.AlertChannelService;
import co.istad.notification.service.ClusterAlertSettingsService;
import co.istad.notification.service.dto.ClusterAlert;
import co.istad.notification.service.port.input.SendNotificationUseCase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class PlatformNotificationKafkaListener {

    private final SendNotificationUseCase sendNotificationUseCase;
    private final ClusterAlertSettingsService clusterAlertSettingsService;
    private final AlertChannelService alertChannelService;

    @KafkaListener(
            topics = {
                    A8sKafkaTopics.WORKSPACE_EVENTS,
                    A8sKafkaTopics.CLUSTER_EVENTS,
                    A8sKafkaTopics.DBAAS_EVENTS,
                    A8sKafkaTopics.ORCHESTRATOR_EVENTS
            },
            groupId = "notification-service-platform-group"
    )
    public void onPlatformEvent(A8sEvent<?> event) {
        log.info("Notification service dispatching notice for event: {}", event.getEventType());
        try {
            if ("WORKSPACE_MEMBER_INVITED".equalsIgnoreCase(event.getEventType())
                    && event.getPayload() instanceof Map<?, ?> map) {
                handleWorkspaceMemberInvited(map);
                return;
            }
            if (("CLUSTER_ALERT_FIRED".equalsIgnoreCase(event.getEventType())
                    || "CLUSTER_ALERT_RESOLVED".equalsIgnoreCase(event.getEventType()))
                    && event.getPayload() instanceof Map<?, ?> map) {
                handleClusterAlertEvent("CLUSTER_ALERT_RESOLVED".equalsIgnoreCase(event.getEventType()), event.getAggregateId(), map);
                return;
            }
            if (("CLUSTER_DEGRADED".equalsIgnoreCase(event.getEventType())
                    || "CLUSTER_ACTIVATED".equalsIgnoreCase(event.getEventType()))
                    && event.getPayload() instanceof Map<?, ?> map) {
                handleClusterLifecycleEvent(event.getEventType(), event.getAggregateId(), map);
                return;
            }

            if ("PROJECT_CLEANUP_FAILED".equalsIgnoreCase(event.getEventType())
                    && event.getPayload() instanceof Map<?, ?> map) {
                handleProjectCleanupFailed(event.getAggregateId(), map);
                return;
            }

            SendNotificationUseCase.SendNotificationCommand cmd = new SendNotificationUseCase.SendNotificationCommand(
                    UUID.randomUUID(),
                    null,
                    null,
                    "Platform Notice: " + event.getEventType(),
                    "Event " + event.getEventType() + " processed for ID: " + event.getAggregateId(),
                    NotificationTone.INFO,
                    NotificationType.SYSTEM_NOTICE,
                    event.toString()
            );
            sendNotificationUseCase.sendNotification(cmd);
        } catch (Exception e) {
            log.error("Failed to send notification for event: {}", event.getEventId(), e);
        }
    }

    private void handleProjectCleanupFailed(UUID projectId, Map<?, ?> payload) {
        UUID ownerId = uuidValue(payload.get("userId"));
        if (ownerId == null) {
            log.warn("Ignoring PROJECT_CLEANUP_FAILED event without an owner for project {}", projectId);
            return;
        }
        String projectName = stringValue(payload.get("projectName"), "A deleted project");
        String reason = stringValue(payload.get("reason"), "No reason was reported.");
        sendNotificationUseCase.sendNotification(new SendNotificationUseCase.SendNotificationCommand(
                ownerId,
                null,
                null,
                projectName + " was deleted, but its cleanup failed",
                "The app may still be running in your cluster. " + reason,
                NotificationTone.ERROR,
                NotificationType.SYSTEM_NOTICE,
                null
        ));
    }

    private void handleWorkspaceMemberInvited(Map<?, ?> payload) {
        String toEmail = stringValue(payload.get("toEmail"), "");
        if (toEmail.isBlank()) {
            log.warn("Ignoring WORKSPACE_MEMBER_INVITED event with missing toEmail");
            return;
        }
        String workspaceName = stringValue(payload.get("workspaceName"), "A8S Workspace");
        String invitedBy = stringValue(payload.get("invitedBy"), "A workspace owner");
        String role = stringValue(payload.get("role"), "DEVELOPER");
        String inviteLink = stringValue(payload.get("inviteLink"), "https://app.seang.shop/team");

        String subject = "You've been invited to join " + workspaceName + " on A8S Cloud";
        String htmlBody = """
                <div style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; max-width: 560px; margin: 0 auto; padding: 28px; background: #0f0f0f; color: #f8fafc; border-radius: 16px; border: 1px solid #262626;">
                  <h2 style="margin: 0 0 12px 0; color: #ffffff; font-size: 20px;">Workspace Invitation</h2>
                  <p style="margin: 0 0 16px 0; line-height: 1.6; color: #d1d5db;">
                    <strong style="color: #ffffff;">%s</strong> invited you to join
                    <strong style="color: #fb923c;">%s</strong> as a
                    <strong style="color: #ffffff;">%s</strong> on A8S Cloud Platform.
                  </p>
                  <p style="margin: 24px 0;">
                    <a href="%s" style="display: inline-block; background: linear-gradient(135deg, #f97316, #dc2626); color: #ffffff; text-decoration: none; font-weight: 700; padding: 12px 22px; border-radius: 10px;">
                      Accept Invitation
                    </a>
                  </p>
                  <p style="margin: 0 0 8px 0; font-size: 13px; color: #9ca3af;">
                    Or copy and paste this link into your browser:
                  </p>
                  <p style="margin: 0 0 16px 0; font-size: 12px; word-break: break-all; color: #fb923c;">
                    %s
                  </p>
                  <p style="margin: 0; font-size: 12px; color: #6b7280;">
                    This invitation expires in 7 days. If you don't have an A8S account yet, you can create one after opening the link.
                  </p>
                </div>
                """.formatted(
                escapeHtml(invitedBy),
                escapeHtml(workspaceName),
                escapeHtml(role),
                escapeHtml(inviteLink),
                escapeHtml(inviteLink)
        );

        UUID recipientUuid = UUID.nameUUIDFromBytes(toEmail.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
        SendNotificationUseCase.SendNotificationCommand cmd = new SendNotificationUseCase.SendNotificationCommand(
                recipientUuid,
                toEmail.trim().toLowerCase(),
                null,
                subject,
                htmlBody,
                NotificationTone.INFO,
                NotificationType.SYSTEM_NOTICE,
                "{\"inviteLink\":\"" + inviteLink + "\",\"role\":\"" + role + "\"}"
        );
        sendNotificationUseCase.sendNotification(cmd);
        log.info("Dispatched WORKSPACE_MEMBER_INVITED email notification to {}", toEmail);
    }

    private void handleClusterAlertEvent(boolean resolved, UUID aggregateId, Map<?, ?> payload) {
        UUID workspaceId = uuidValue(payload.get("workspaceId"));
        UUID clusterId = uuidValue(payload.get("clusterId"));
        if (clusterId == null) {
            clusterId = aggregateId;
        }
        String clusterName = stringValue(payload.get("clusterName"), clusterId != null ? clusterId.toString() : "Cluster");
        String clusterMode = stringValue(payload.get("clusterMode"), "CLUSTER");
        String category = stringValue(payload.get("category"), "LIFECYCLE");
        String severity = stringValue(payload.get("severity"), resolved ? "RESOLVED" : "WARNING");
        String alertKey = stringValue(payload.get("alertKey"), "CLUSTER_ALERT");
        String summary = stringValue(payload.get("summary"), resolved ? "Cluster Alert Resolved" : "Cluster Alert Triggered");
        String details = stringValue(payload.get("details"), "");
        String fallbackEmail = stringValue(payload.get("fallbackEmail"), "");

        dispatch(new ClusterAlert(workspaceId, clusterId, clusterName, clusterMode, resolved,
                category, severity, alertKey, summary, details), fallbackEmail);
    }

    private void handleClusterLifecycleEvent(String eventType, UUID aggregateId, Map<?, ?> payload) {
        UUID workspaceId = uuidValue(payload.get("workspaceId"));
        UUID clusterId = uuidValue(payload.get("id"));
        if (clusterId == null) {
            clusterId = aggregateId;
        }
        String clusterName = stringValue(payload.get("name"), clusterId != null ? clusterId.toString() : "Cluster");
        String ownershipType = stringValue(payload.get("ownershipType"), "");
        String planTierTag = stringValue(payload.get("planTierTag"), "");
        String clusterMode = "SELL".equalsIgnoreCase(planTierTag) ? "PLATFORM" : (ownershipType.isBlank() ? "BYOC" : ownershipType);
        boolean isActivated = "CLUSTER_ACTIVATED".equalsIgnoreCase(eventType);

        dispatch(new ClusterAlert(
                workspaceId,
                clusterId,
                clusterName,
                clusterMode,
                isActivated,
                "LIFECYCLE",
                isActivated ? "RESOLVED" : "CRITICAL",
                "CLUSTER_LIFECYCLE_STATUS",
                isActivated ? "Cluster is now Active & Healthy" : "Cluster entered Degraded state",
                isActivated
                        ? "Cluster '" + clusterName + "' is active and ready to serve workloads."
                        : "Cluster '" + clusterName + "' reported a degraded status. Check the cluster logs & node health in A8S Cloud."
        ), "");
    }

    /** The cluster's own email settings first, then the account's channels; neither can stop the other. */
    private void dispatch(ClusterAlert alert, String fallbackEmail) {
        try {
            clusterAlertSettingsService.dispatchClusterAlert(
                    alert.ownerId(), alert.clusterId(), alert.clusterName(), alert.clusterMode(), alert.resolved(),
                    alert.category(), alert.severity(), alert.alertKey(), alert.summary(), alert.details(), fallbackEmail);
        } catch (RuntimeException ex) {
            log.error("Email alert {} failed for cluster {}", alert.alertKey(), alert.clusterId(), ex);
        }
        alertChannelService.dispatch(alert);
    }

    private UUID uuidValue(Object value) {
        if (value == null) return null;
        if (value instanceof UUID u) return u;
        String s = value.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private String stringValue(Object value, String fallback) {
        if (value == null) return fallback;
        String s = value.toString().trim();
        return s.isEmpty() ? fallback : s;
    }

    private String escapeHtml(String value) {
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}

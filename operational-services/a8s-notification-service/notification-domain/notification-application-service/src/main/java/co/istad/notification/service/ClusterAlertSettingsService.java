package co.istad.notification.service;

import co.istad.notification.domain.enums.NotificationTone;
import co.istad.notification.domain.enums.NotificationType;
import co.istad.notification.service.dto.ClusterAlertSettings;
import co.istad.notification.service.port.input.SendNotificationUseCase;
import co.istad.notification.service.port.output.ClusterAlertSettingsRepositoryPort;
import co.istad.notification.service.port.output.EmailNotificationPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ClusterAlertSettingsService {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);

    private final ClusterAlertSettingsRepositoryPort repositoryPort;
    private final AlertCooldownTracker cooldownTracker;
    private final SendNotificationUseCase sendNotificationUseCase;
    private final ObjectProvider<EmailNotificationPort> emailNotificationPortProvider;

    @Value("${a8s.frontend.base-url:https://app.seang.shop}")
    private String frontendBaseUrl;

    @Transactional(readOnly = true)
    public List<ClusterAlertSettings> getAllByWorkspaceId(UUID workspaceId) {
        return repositoryPort.findAllByWorkspaceId(workspaceId);
    }

    @Transactional(readOnly = true)
    public Optional<ClusterAlertSettings> findClusterOverride(UUID workspaceId, UUID clusterId) {
        if (workspaceId == null || clusterId == null) {
            return Optional.empty();
        }
        return repositoryPort.findByWorkspaceIdAndClusterId(workspaceId, clusterId);
    }

    @Transactional(readOnly = true)
    public ClusterAlertSettings getEffectiveSettings(UUID workspaceId, UUID clusterId) {
        if (workspaceId != null && clusterId != null) {
            Optional<ClusterAlertSettings> override = repositoryPort.findByWorkspaceIdAndClusterId(workspaceId, clusterId);
            if (override.isPresent()) {
                return override.get();
            }
        }
        if (workspaceId != null) {
            Optional<ClusterAlertSettings> wsDefault = repositoryPort.findWorkspaceDefault(workspaceId);
            if (wsDefault.isPresent()) {
                return wsDefault.get();
            }
        }
        return ClusterAlertSettings.defaultFor(workspaceId, clusterId);
    }

    @Transactional
    public ClusterAlertSettings saveWorkspaceDefault(UUID workspaceId, ClusterAlertSettings input) {
        Optional<ClusterAlertSettings> existing = repositoryPort.findWorkspaceDefault(workspaceId);
        ClusterAlertSettings normalized = normalize(existing.map(ClusterAlertSettings::id).orElse(null), workspaceId, null, input);
        return repositoryPort.save(normalized);
    }

    @Transactional
    public ClusterAlertSettings saveClusterOverride(UUID workspaceId, UUID clusterId, ClusterAlertSettings input) {
        Optional<ClusterAlertSettings> existing = repositoryPort.findByWorkspaceIdAndClusterId(workspaceId, clusterId);
        ClusterAlertSettings normalized = normalize(existing.map(ClusterAlertSettings::id).orElse(null), workspaceId, clusterId, input);
        return repositoryPort.save(normalized);
    }

    @Transactional
    public void deleteClusterOverride(UUID clusterId) {
        repositoryPort.deleteByClusterId(clusterId);
    }

    public void sendTestAlertEmail(String toEmail, String clusterName, String clusterMode) {
        if (toEmail == null || toEmail.isBlank()) {
            throw new IllegalArgumentException("Recipient email address is required");
        }
        EmailNotificationPort emailPort = emailNotificationPortProvider.getIfAvailable();
        if (emailPort == null) {
            throw new IllegalStateException("Email notification adapter is not configured");
        }
        String safeCluster = (clusterName != null && !clusterName.isBlank()) ? clusterName.trim() : "A8S Cluster";
        String safeMode = (clusterMode != null && !clusterMode.isBlank()) ? clusterMode.trim() : "PLATFORM";
        String subject = "[A8S Alert Test] Email notifications active for " + safeCluster;
        String html = buildAlertHtml(
                "TEST",
                safeCluster,
                safeMode,
                "Test Email Alert",
                "This is a test alert from A8S Cloud Platform. Your email alert pipeline is working properly for Full Bootstrapped, Fresh, and Imported / BYOC clusters.",
                "If you received this email, real-time alerts for Agent Disconnects, Node Health, Pod CrashLoopBackOff/OOMKilled, and Metric Thresholds will deliver to this inbox.",
                frontendBaseUrl + "/clusters"
        );
        emailPort.deliverEmail(toEmail.trim(), subject, html);
    }

    public void dispatchClusterAlert(
            UUID workspaceId,
            UUID clusterId,
            String clusterName,
            String clusterMode,
            boolean resolved,
            String category,
            String severity,
            String alertKey,
            String summary,
            String details,
            String fallbackEmail
    ) {
        ClusterAlertSettings settings = getEffectiveSettings(workspaceId, clusterId);
        if (!settings.emailEnabled() && (fallbackEmail == null || fallbackEmail.isBlank())) {
            log.debug("Email alerts disabled for workspace={} cluster={}; skipping {}", workspaceId, clusterId, alertKey);
            return;
        }
        if (settings.emailEnabled() && !isCategoryEnabled(settings, category)) {
            log.debug("Category {} disabled for cluster={}; skipping {}", category, clusterId, alertKey);
            return;
        }

        if (resolved) {
            if (!settings.sendResolvedEmail()) {
                cooldownTracker.markResolvedAndWasActive(clusterId, alertKey);
                return;
            }
            if (!cooldownTracker.markResolvedAndWasActive(clusterId, alertKey)) {
                log.debug("Alert {} on cluster {} was not active; skipping resolved email", alertKey, clusterId);
                return;
            }
        } else {
            if (!cooldownTracker.shouldFireAndRecord(clusterId, alertKey, settings.cooldownMinutes())) {
                log.debug("Alert {} on cluster {} suppressed by {}m cooldown", alertKey, clusterId, settings.cooldownMinutes());
                return;
            }
        }

        Set<String> recipients = new LinkedHashSet<>();
        if (settings.emailEnabled() && settings.recipientEmails() != null) {
            for (String email : settings.recipientEmails()) {
                if (email != null && !email.isBlank()) {
                    recipients.add(email.trim().toLowerCase());
                }
            }
        }
        if (recipients.isEmpty() && fallbackEmail != null && !fallbackEmail.isBlank()) {
            recipients.add(fallbackEmail.trim().toLowerCase());
        }
        if (recipients.isEmpty()) {
            log.debug("No recipient emails configured for workspace={} cluster={}", workspaceId, clusterId);
            return;
        }

        String safeCluster = (clusterName != null && !clusterName.isBlank()) ? clusterName : String.valueOf(clusterId);
        String safeMode = (clusterMode != null && !clusterMode.isBlank()) ? clusterMode : "CLUSTER";
        String badge = resolved ? "RESOLVED" : (severity != null && !severity.isBlank() ? severity.toUpperCase() : "WARNING");
        String subject = String.format("[%s] %s — %s", badge, safeCluster, summary);
        String clusterUrl = frontendBaseUrl + "/clusters";
        String htmlBody = buildAlertHtml(badge, safeCluster, safeMode, summary, details, "Alert Key: " + alertKey, clusterUrl);

        NotificationTone tone = resolved
                ? NotificationTone.SUCCESS
                : ("CRITICAL".equalsIgnoreCase(badge) ? NotificationTone.ERROR : NotificationTone.WARNING);

        for (String email : recipients) {
            UUID recipientUuid = UUID.nameUUIDFromBytes(email.getBytes(StandardCharsets.UTF_8));
            SendNotificationUseCase.SendNotificationCommand cmd = new SendNotificationUseCase.SendNotificationCommand(
                    recipientUuid,
                    email,
                    null,
                    subject,
                    htmlBody,
                    tone,
                    NotificationType.SYSTEM_NOTICE,
                    "{\"clusterId\":\"" + clusterId + "\",\"alertKey\":\"" + escapeJson(alertKey) + "\",\"severity\":\"" + badge + "\"}"
            );
            sendNotificationUseCase.sendNotification(cmd);
        }
        log.info("Dispatched {} alert email ({}) for cluster {} to {} recipient(s)", badge, alertKey, safeCluster, recipients.size());
    }

    /** True when these settings already send alerts of this category to the address. */
    boolean mails(UUID workspaceId, UUID clusterId, String category, String email) {
        ClusterAlertSettings settings = getEffectiveSettings(workspaceId, clusterId);
        return settings.emailEnabled()
                && isCategoryEnabled(settings, category)
                && settings.recipientEmails() != null
                && settings.recipientEmails().stream().anyMatch(e -> e != null && e.trim().equalsIgnoreCase(email));
    }

    private boolean isCategoryEnabled(ClusterAlertSettings settings, String category) {
        if (category == null || category.isBlank()) {
            return true;
        }
        return switch (category.trim().toUpperCase()) {
            case "DISCONNECT", "CONNECTIVITY" -> settings.alertOnDisconnect();
            case "NODE", "NODE_HEALTH" -> settings.alertOnNodeUnhealthy();
            case "POD", "POD_CRASH" -> settings.alertOnPodCrash();
            case "METRIC", "THRESHOLD" -> settings.alertOnMetricThreshold();
            case "LIFECYCLE", "BOOTSTRAP" -> settings.alertOnLifecycle();
            default -> true;
        };
    }

    private ClusterAlertSettings normalize(UUID existingId, UUID workspaceId, UUID clusterId, ClusterAlertSettings input) {
        List<String> cleanEmails = input.recipientEmails() == null
                ? List.of()
                : input.recipientEmails().stream()
                .filter(e -> e != null && !e.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        int cooldown = input.cooldownMinutes() > 0 ? Math.min(input.cooldownMinutes(), 1440) : 15;
        return new ClusterAlertSettings(
                existingId != null ? existingId : UUID.randomUUID(),
                workspaceId,
                clusterId,
                input.emailEnabled(),
                cleanEmails,
                input.alertOnDisconnect(),
                input.alertOnNodeUnhealthy(),
                input.alertOnPodCrash(),
                input.alertOnMetricThreshold(),
                input.alertOnLifecycle(),
                cooldown,
                input.sendResolvedEmail(),
                Instant.now()
        );
    }

    String buildAlertHtml(
            String badge,
            String clusterName,
            String clusterMode,
            String summary,
            String details,
            String footerNote,
            String actionUrl
    ) {
        String badgeBg = switch (badge) {
            case "CRITICAL" -> "#dc2626";
            case "RESOLVED" -> "#059669";
            case "TEST" -> "#2563eb";
            default -> "#d97706";
        };
        String timestamp = UTC_FMT.format(Instant.now());
        return """
                <div style="font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; max-width: 600px; margin: 0 auto; padding: 28px; background: #0f172a; color: #f8fafc; border-radius: 16px; border: 1px solid #1e293b;">
                  <div style="margin-bottom: 16px;">
                    <span style="display: inline-block; background: %s; color: #ffffff; font-size: 11px; font-weight: 700; letter-spacing: 0.08em; padding: 4px 10px; border-radius: 999px;">%s</span>
                    <span style="margin-left: 8px; font-size: 12px; color: #94a3b8;">%s</span>
                  </div>
                  <h2 style="margin: 0 0 8px 0; color: #ffffff; font-size: 20px;">%s</h2>
                  <p style="margin: 0 0 16px 0; font-size: 13px; color: #94a3b8;">
                    Cluster: <strong style="color: #e2e8f0;">%s</strong> &middot; Mode: <strong style="color: #e2e8f0;">%s</strong>
                  </p>
                  <div style="background: #1e293b; border: 1px solid #334155; border-radius: 10px; padding: 14px 16px; margin-bottom: 20px; font-size: 13px; line-height: 1.6; color: #e2e8f0; white-space: pre-wrap;">%s</div>
                  <p style="margin: 0 0 20px 0;">
                    <a href="%s" style="display: inline-block; background: #0f56b3; color: #ffffff; text-decoration: none; font-weight: 600; padding: 10px 20px; border-radius: 10px; font-size: 13px;">
                      Open Clusters in A8S Cloud
                    </a>
                  </p>
                  <p style="margin: 0; font-size: 11px; color: #64748b;">%s</p>
                </div>
                """.formatted(
                badgeBg,
                escapeHtml(badge),
                escapeHtml(timestamp),
                escapeHtml(summary),
                escapeHtml(clusterName),
                escapeHtml(clusterMode),
                escapeHtml(details != null ? details : ""),
                escapeHtml(actionUrl),
                escapeHtml(footerNote != null ? footerNote : "")
        );
    }

    private String escapeHtml(String value) {
        if (value == null) return "";
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private String escapeJson(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}

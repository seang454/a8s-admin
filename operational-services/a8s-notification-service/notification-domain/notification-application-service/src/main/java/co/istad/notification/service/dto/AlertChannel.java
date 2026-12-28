package co.istad.notification.service.dto;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * One place where an account gets its cluster alerts.
 *
 * @param ownerId     the account (user id); clusters carry the same id as their owner
 * @param destination an email address or a Telegram chat id
 */
public record AlertChannel(
        UUID id,
        UUID ownerId,
        Type type,
        String name,
        String destination,
        boolean enabled,
        boolean alertOnDisconnect,
        boolean alertOnNodeUnhealthy,
        boolean alertOnPodCrash,
        boolean alertOnMetricThreshold,
        boolean alertOnLifecycle,
        boolean sendResolved,
        Instant createdAt,
        Instant updatedAt,
        Instant lastSentAt,
        String lastError
) {
    public enum Type { EMAIL, TELEGRAM }

    public boolean wants(String category) {
        return switch (category == null ? "" : category.trim().toUpperCase(Locale.ROOT)) {
            case "DISCONNECT", "CONNECTIVITY" -> alertOnDisconnect;
            case "NODE", "NODE_HEALTH" -> alertOnNodeUnhealthy;
            case "POD", "POD_CRASH" -> alertOnPodCrash;
            case "METRIC", "THRESHOLD" -> alertOnMetricThreshold;
            case "LIFECYCLE", "BOOTSTRAP" -> alertOnLifecycle;
            default -> true;
        };
    }
}

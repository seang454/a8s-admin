package co.istad.notification.application.dto;

import co.istad.notification.service.dto.AlertChannel;

import java.time.Instant;
import java.util.UUID;

public record AlertChannelResponse(
        UUID id,
        AlertChannel.Type type,
        String name,
        String destination,
        boolean enabled,
        boolean alertOnDisconnect,
        boolean alertOnNodeUnhealthy,
        boolean alertOnPodCrash,
        boolean alertOnMetricThreshold,
        boolean alertOnLifecycle,
        boolean sendResolved,
        Instant lastSentAt,
        String lastError
) {
    public static AlertChannelResponse from(AlertChannel c) {
        return new AlertChannelResponse(c.id(), c.type(), c.name(), c.destination(),
                c.enabled(), c.alertOnDisconnect(), c.alertOnNodeUnhealthy(), c.alertOnPodCrash(),
                c.alertOnMetricThreshold(), c.alertOnLifecycle(), c.sendResolved(), c.lastSentAt(), c.lastError());
    }
}

package co.istad.notification.application.dto;

import co.istad.notification.service.dto.AlertChannel;
import co.istad.notification.service.dto.AlertChannelInput;

/** Switches that are left out are on. */
public record AlertChannelRequest(
        AlertChannel.Type type,
        String name,
        String destination,
        Boolean enabled,
        Boolean alertOnDisconnect,
        Boolean alertOnNodeUnhealthy,
        Boolean alertOnPodCrash,
        Boolean alertOnMetricThreshold,
        Boolean alertOnLifecycle,
        Boolean sendResolved
) {
    public AlertChannelInput toInput() {
        return new AlertChannelInput(type, name, destination, on(enabled), on(alertOnDisconnect),
                on(alertOnNodeUnhealthy), on(alertOnPodCrash), on(alertOnMetricThreshold), on(alertOnLifecycle),
                on(sendResolved));
    }

    private static boolean on(Boolean value) {
        return value == null || value;
    }
}

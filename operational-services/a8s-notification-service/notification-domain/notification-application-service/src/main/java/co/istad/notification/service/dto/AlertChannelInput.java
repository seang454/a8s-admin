package co.istad.notification.service.dto;

/** What the user typed. */
public record AlertChannelInput(
        AlertChannel.Type type,
        String name,
        String destination,
        boolean enabled,
        boolean alertOnDisconnect,
        boolean alertOnNodeUnhealthy,
        boolean alertOnPodCrash,
        boolean alertOnMetricThreshold,
        boolean alertOnLifecycle,
        boolean sendResolved
) {
}

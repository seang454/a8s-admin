package co.istad.notification.service.dto;

import java.util.Locale;
import java.util.UUID;

/** A cluster problem that started, or ended when {@code resolved}. */
public record ClusterAlert(
        UUID ownerId,
        UUID clusterId,
        String clusterName,
        String clusterMode,
        boolean resolved,
        String category,
        String severity,
        String alertKey,
        String summary,
        String details
) {
    public String badge() {
        if (resolved) {
            return "RESOLVED";
        }
        return severity != null && !severity.isBlank() ? severity.trim().toUpperCase(Locale.ROOT) : "WARNING";
    }

    public String displayName() {
        return clusterName != null && !clusterName.isBlank() ? clusterName : String.valueOf(clusterId);
    }
}

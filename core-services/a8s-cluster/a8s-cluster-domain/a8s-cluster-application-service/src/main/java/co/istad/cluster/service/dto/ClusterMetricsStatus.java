package co.istad.cluster.service.dto;

/**
 * Whether central monitoring receives this cluster's metrics.
 *
 * @param mode               "remote_write" (the cluster sends) or "thanos_sidecar" (central monitoring connects in)
 * @param lastSeenSecondsAgo null when nothing was seen in the last six hours
 */
public record ClusterMetricsStatus(State state, String mode, Long lastSeenSecondsAgo) {
    public enum State {
        RECEIVING,
        NOT_RECEIVING,
        /** Central monitoring did not answer, which says nothing about the cluster. */
        UNKNOWN
    }
}

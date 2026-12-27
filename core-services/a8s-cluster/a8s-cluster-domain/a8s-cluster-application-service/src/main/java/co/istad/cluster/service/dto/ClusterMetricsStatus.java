package co.istad.cluster.service.dto;

/**
 * Whether central monitoring receives this cluster's metrics.
 *
 * @param mode               "remote_write" (the cluster sends) or "thanos_sidecar" (central monitoring connects in)
 * @param lastSeenSecondsAgo null when nothing was seen in the last six hours
 * @param address            where central monitoring connects for gRPC, or null
 */
public record ClusterMetricsStatus(State state, String mode, Long lastSeenSecondsAgo, String address) {
    public enum State {
        RECEIVING,
        NOT_RECEIVING,
        /** gRPC is chosen, but nobody entered where to connect. */
        NO_ADDRESS,
        /** The address is known, but central monitoring does not have it in its list yet. */
        WAITING,
        /** Central monitoring did not answer, which says nothing about the cluster. */
        UNKNOWN
    }
}

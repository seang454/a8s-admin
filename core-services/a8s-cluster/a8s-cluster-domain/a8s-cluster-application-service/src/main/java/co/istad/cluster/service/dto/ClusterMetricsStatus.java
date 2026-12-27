package co.istad.cluster.service.dto;

/**
 * Whether central monitoring receives this cluster's metrics.
 *
 * @param mode               "remote_write" (the cluster sends) or "thanos_sidecar" (central monitoring connects in)
 * @param lastSeenSecondsAgo null when nothing was seen in the last six hours
 * @param address            where central monitoring connects for gRPC, or null
 * @param openToOthers       the gRPC port also let A8S in, so it is not limited to central monitoring
 * @param allowedIp          the only address that port should allow, or null when it is not configured
 */
public record ClusterMetricsStatus(State state, String mode, Long lastSeenSecondsAgo, String address,
                                   boolean openToOthers, String allowedIp) {

    public ClusterMetricsStatus(State state, String mode, Long lastSeenSecondsAgo, String address) {
        this(state, mode, lastSeenSecondsAgo, address, false, null);
    }

    public ClusterMetricsStatus openToOthers(String allowedIp) {
        return new ClusterMetricsStatus(state, mode, lastSeenSecondsAgo, address, true, allowedIp);
    }

    public enum State {
        RECEIVING,
        NOT_RECEIVING,
        /** gRPC is chosen, but nobody entered where to connect. */
        NO_ADDRESS,
        /** A8S is finding out whether this very cluster answers at the address. */
        CHECKING,
        /** Nothing has answered the check for minutes. */
        UNREACHABLE,
        /** Something answers, but does not say which cluster it is. */
        NO_CLUSTER_ID,
        /** Nothing can check it right now, so an admin has to decide. */
        WAITING_APPROVAL,
        REFUSED,
        /** The address is approved, but central monitoring does not have it in its list yet. */
        WAITING,
        /** Something answers there, but it is another cluster: a typing mistake, or worse. */
        WRONG_CLUSTER,
        /** Central monitoring did not answer, which says nothing about the cluster. */
        UNKNOWN
    }
}

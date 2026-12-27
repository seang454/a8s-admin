package co.istad.cluster.domain.enums;

public enum ClusterStatus {
    PENDING,
    CONNECTED,
    INSPECTING,
    CONFLICT_PAUSED,
    BOOTSTRAPPING,
    ACTIVE,
    DEGRADED,
    DISCONNECTED,
    DELETING,
    CLEANUP_FAILED,
    DECOMMISSIONED
}

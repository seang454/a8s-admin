package co.istad.cluster.application.scheduler;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.port.output.CentralMonitoringPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Keeps the central list equal to the approved gRPC clusters. It always writes the whole list, so a cluster that
 * was removed, refused, moved or switched to Remote Write disappears without anyone having to remember it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CentralTargetsScheduler {

    private static final Set<ClusterStatus> NOT_RUNNING = Set.of(
            ClusterStatus.PENDING, ClusterStatus.DELETING, ClusterStatus.CLEANUP_FAILED, ClusterStatus.DECOMMISSIONED);

    private final ClusterRepositoryPort clusters;
    private final CentralMonitoringPort central;
    private volatile State state = new State(false, null, 0, null);

    /**
     * @param automatic false when A8S has no login for the central cluster
     * @param error     why the last update failed, or null
     * @param listed    how many clusters the list holds after the last successful update
     */
    public record State(boolean automatic, String error, int listed, Instant updatedAt) {}

    public State state() {
        return new State(central.isConfigured(), state.error(), state.listed(), state.updatedAt());
    }

    @Scheduled(fixedDelayString = "${platform.telemetry.central-sync-ms:60000}", initialDelayString = "20000")
    public synchronized void sync() {
        if (!central.isConfigured()) return;
        try {
            // Reading the clusters first: if that fails, the list must stay as it is.
            List<String> addresses = clusters.findAll().stream().filter(CentralTargetsScheduler::belongs)
                    .map(ClusterAggregate::metricsAddress).distinct().sorted().toList();
            central.replaceTargets(addresses);
            state = new State(true, null, addresses.size(), Instant.now());
        } catch (Exception ex) {
            if (state.error() == null) log.warn("Could not update the central list: {}", ex.getMessage());
            state = new State(true, String.valueOf(ex.getMessage()), state.listed(), state.updatedAt());
        }
    }

    /** After a decision, so nobody has to wait a minute to see it work. */
    public void syncSoon() {
        Thread.startVirtualThread(this::sync);
    }

    private static boolean belongs(ClusterAggregate cluster) {
        return cluster.metricsApproved() && cluster.getStatus() != null && !NOT_RUNNING.contains(cluster.getStatus());
    }
}

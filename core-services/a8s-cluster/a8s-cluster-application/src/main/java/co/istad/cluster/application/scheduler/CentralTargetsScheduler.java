package co.istad.cluster.application.scheduler;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.port.output.CentralMonitoringPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import co.istad.cluster.service.port.output.TrustedOwnersPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Decides which gRPC clusters central monitoring reads, and keeps the central list equal to that.
 *
 * <p>A new address first goes to a separate checker. It joins the real list once the checker saw that this very
 * cluster answers there. Clusters on the real list are watched too, and taken off when they answer as another one.
 * The whole list is written every time, so a cluster that was removed, refused, moved or switched to Remote Write
 * disappears without anyone having to remember it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class CentralTargetsScheduler {

    private static final Set<ClusterStatus> NOT_RUNNING = Set.of(
            ClusterStatus.PENDING, ClusterStatus.DELETING, ClusterStatus.CLEANUP_FAILED, ClusterStatus.DECOMMISSIONED);
    /** A short interruption must not hand every waiting cluster to the admins. */
    private static final Duration PATIENCE = Duration.ofMinutes(5);

    private final ClusterRepositoryPort clusters;
    private final CentralMonitoringPort central;
    private final TrustedOwnersPort trustedOwners;
    private volatile State state = new State(false, null, 0, null, false, null, 0);
    private volatile Instant checksFailSince;
    private volatile String checkError;

    /**
     * @param automatic  false when A8S has no login for the central cluster
     * @param error      why the last update failed, or null
     * @param listed     how many clusters the list holds after the last successful update
     * @param checks     whether new clusters are checked and approved automatically
     * @param checkError why they are not, or null
     * @param toDecide   how many clusters wait for an admin
     */
    public record State(boolean automatic, String error, int listed, Instant updatedAt,
                        boolean checks, String checkError, long toDecide) {}

    public State state() {
        boolean checks = checksWork();
        return new State(central.isConfigured(), state.error(), state.listed(), state.updatedAt(), checks,
                checks || !central.isConfigured() ? null : checkError, clusters.findAll().stream().filter(this::needsAdmin).count());
    }

    private boolean checksWork() {
        Instant since = checksFailSince;
        return central.isConfigured() && (since == null || Duration.between(since, Instant.now()).compareTo(PATIENCE) < 0);
    }

    /**
     * A cluster that answers as another one, or any waiting cluster while nothing checks them. One without an ID is
     * not listed: its owner has to finish the setup, and approving would not help.
     */
    public boolean needsAdmin(ClusterAggregate cluster) {
        if (!running(cluster) || cluster.metricsAddress() == null || cluster.metricsApproved() || cluster.metricsRefused()) {
            return false;
        }
        String problem = cluster.metricsProblemNow();
        return problem == null ? !checksWork() : problem.equals(ClusterAggregate.WRONG_CLUSTER);
    }

    @Scheduled(fixedDelayString = "${platform.telemetry.central-sync-ms:60000}", initialDelayString = "20000")
    public synchronized void sync() {
        try {
            approveTrusted();
        } catch (Exception ex) {
            log.warn("Could not approve the clusters of trusted owners: {}", ex.getMessage());
        }
        if (!central.isConfigured()) return;
        try {
            check();
            checksFailSince = null;
            checkError = null;
        } catch (Exception ex) {
            if (checksFailSince == null) {
                log.warn("Could not check gRPC clusters: {}", ex.getMessage());
                checksFailSince = Instant.now();
            }
            checkError = String.valueOf(ex.getMessage());
        }
        try {
            // Reading the clusters first: if that fails, the list must stay as it is.
            List<String> addresses = clusters.findAll().stream()
                    .filter(cluster -> running(cluster) && cluster.metricsApproved())
                    .map(ClusterAggregate::metricsAddress).distinct().sorted().toList();
            central.replaceTargets(addresses);
            state = new State(true, null, addresses.size(), Instant.now(), true, null, 0);
        } catch (Exception ex) {
            if (state.error() == null) log.warn("Could not update the central list: {}", ex.getMessage());
            state = new State(true, String.valueOf(ex.getMessage()), state.listed(), state.updatedAt(), true, null, 0);
        }
    }

    /** After a decision, so nobody has to wait a minute to see it work. */
    public void syncSoon() {
        Thread.startVirtualThread(this::sync);
    }

    /** Needs only the database, so it can also run while an admin waits for the answer. */
    public void approveTrusted() {
        Set<UUID> trusted = trustedOwners.findAll();
        if (trusted.isEmpty()) return;
        for (ClusterAggregate cluster : customers()) {
            boolean waiting = !cluster.metricsApproved() && cluster.metricsProblemNow() == null;
            if (waiting && cluster.getWorkspaceId() != null && trusted.contains(cluster.getWorkspaceId())) {
                update(cluster, one -> one.decideMetrics(true));
            }
        }
    }

    private void check() {
        List<ClusterAggregate> customers = customers();

        Map<String, List<String>> live = central.seenByThanos();
        for (ClusterAggregate cluster : customers) {
            List<String> ids = live.get(cluster.metricsAddress());
            String problem = cluster.metricsApproved() && ids != null ? problemOf(cluster, ids) : null;
            if (problem != null) {
                log.warn("Cluster {} is taken off the central list: {}", cluster.getId(), problem);
                update(cluster, one -> one.reportMetricsProblem(problem));
            }
        }

        List<ClusterAggregate> candidates = customers.stream().filter(cluster -> !cluster.metricsApproved()).toList();
        central.replaceCandidates(candidates.stream().map(ClusterAggregate::metricsAddress).distinct().sorted().toList());
        if (candidates.isEmpty()) return;
        Map<String, List<String>> checked = central.seenByChecker();
        for (ClusterAggregate cluster : candidates) {
            List<String> ids = checked.get(cluster.metricsAddress());
            if (ids == null) continue; // not reached, or not yet
            String problem = problemOf(cluster, ids);
            if (problem == null) {
                log.info("Cluster {} answers at {} and is approved.", cluster.getId(), cluster.metricsAddress());
                update(cluster, one -> one.decideMetrics(true));
            } else if (!problem.equals(cluster.metricsProblemNow())) {
                update(cluster, one -> one.reportMetricsProblem(problem));
            }
        }
    }

    /** Every part must carry this cluster's own ID: a part without one would answer in everybody's name. */
    private static String problemOf(ClusterAggregate cluster, List<String> ids) {
        String own = cluster.getId().toString();
        if (ids.stream().anyMatch(id -> !id.isEmpty() && !id.equalsIgnoreCase(own))) return ClusterAggregate.WRONG_CLUSTER;
        return ids.isEmpty() || ids.contains("") ? ClusterAggregate.NO_CLUSTER_ID : null;
    }

    /** Running gRPC clusters that are not A8S's own and were not refused. */
    private List<ClusterAggregate> customers() {
        return clusters.findAll().stream()
                .filter(cluster -> running(cluster) && cluster.metricsAddress() != null && !cluster.metricsRefused()
                        && !"MANAGED".equalsIgnoreCase(cluster.getOwnershipType()))
                .toList();
    }

    /** On a fresh copy, because the owner or an admin may have changed the cluster while the check ran. */
    private void update(ClusterAggregate cluster, Consumer<ClusterAggregate> change) {
        clusters.findById(cluster.getId())
                .filter(fresh -> cluster.metricsAddress().equals(fresh.metricsAddress()) && !fresh.metricsRefused())
                .ifPresent(fresh -> {
                    change.accept(fresh);
                    clusters.save(fresh);
                    if (fresh != cluster) change.accept(cluster);
                });
    }

    private static boolean running(ClusterAggregate cluster) {
        return cluster.getStatus() != null && !NOT_RUNNING.contains(cluster.getStatus());
    }
}

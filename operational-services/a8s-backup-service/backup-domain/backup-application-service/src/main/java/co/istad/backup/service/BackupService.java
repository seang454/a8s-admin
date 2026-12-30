package co.istad.backup.service;

import co.istad.backup.domain.BackupPlan;
import co.istad.backup.domain.BackupRun;
import co.istad.backup.domain.DatabaseTarget;
import co.istad.backup.domain.RunStatus;
import co.istad.backup.service.BackupException.Reason;
import co.istad.backup.service.port.BackupStorePort;
import co.istad.backup.service.port.DatabasePort;
import co.istad.backup.service.port.DatabasePort.JobStatus;
import co.istad.backup.service.port.StoragePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Service
@Slf4j
public class BackupService {

    private static final Duration SHORTEST_INTERVAL = Duration.ofMinutes(5);
    /** A job ends after three hours by itself. */
    private static final Duration LONGEST_JOB = Duration.ofHours(4);
    private static final int MAX_FAILURES = 3;
    private static final int MAX_KEEP = 100;

    public record Overview(BackupPlan plan, List<BackupRun> runs) {}

    public record File(String name, long size, InputStream content) {}

    private final BackupStorePort store;
    private final StoragePort storage;
    private final DatabasePort databases;
    private final ZoneId zone;
    private final Clock clock;
    /** Two starts at the same moment would both see that nothing runs. */
    private final Map<UUID, Object> locks = new ConcurrentHashMap<>();

    @Autowired
    public BackupService(BackupStorePort store, StoragePort storage, DatabasePort databases,
                         @Value("${a8s.backup.time-zone:Asia/Phnom_Penh}") String zone) {
        this(store, storage, databases, ZoneId.of(zone), Clock.systemUTC());
    }

    BackupService(BackupStorePort store, StoragePort storage, DatabasePort databases, ZoneId zone, Clock clock) {
        this.store = store;
        this.storage = storage;
        this.databases = databases;
        this.zone = zone;
        this.clock = clock;
    }

    public Overview overview(UUID databaseId, String authorization) {
        DatabaseTarget target = databases.find(databaseId, authorization);
        return overview(target);
    }

    private Overview overview(DatabaseTarget target) {
        BackupPlan plan = store.findPlan(target.databaseId()).orElseGet(() -> {
            BackupPlan none = new BackupPlan();
            none.setTarget(target);
            return none;
        });
        return new Overview(plan, store.findRuns(target.databaseId()));
    }

    /** @param schedule null or blank for backups by hand only */
    public Overview savePlan(UUID databaseId, boolean enabled, String schedule, Instant startAt, int keep, String authorization) {
        DatabaseTarget target = databases.find(databaseId, authorization);
        requireSupported(target);
        if (keep < 1 || keep > MAX_KEEP) {
            throw new BackupException(Reason.INVALID, "Keep between 1 and 100 backups.");
        }
        BackupPlan plan = store.findPlan(databaseId).orElseGet(BackupPlan::new);
        plan.setTarget(target.withPermit(databases.askPermit(target, authorization)));
        plan.setSchedule(schedule == null || schedule.isBlank() ? null : schedule.trim());
        plan.setEnabled(enabled && plan.getSchedule() != null);
        plan.setStartAt(startAt);
        plan.setKeep(keep);
        Instant now = clock.instant();
        plan.setSavedAt(now);
        plan.setNextAt(plan.isEnabled() ? next(plan.getSchedule(), startAt != null && startAt.isAfter(now) ? startAt : now) : null);
        store.save(plan);
        return overview(target);
    }

    private Instant next(String schedule, Instant after) {
        CronExpression cron;
        try {
            cron = CronExpression.parse("0 " + schedule);
        } catch (IllegalArgumentException ex) {
            throw new BackupException(Reason.INVALID, "This schedule is not valid.");
        }
        ZonedDateTime first = cron.next(after.atZone(zone));
        ZonedDateTime second = first == null ? null : cron.next(first);
        if (first == null) {
            throw new BackupException(Reason.INVALID, "This schedule never runs.");
        }
        if (second != null && Duration.between(first, second).compareTo(SHORTEST_INTERVAL) < 0) {
            throw new BackupException(Reason.INVALID, "Leave at least 5 minutes between two backups.");
        }
        return first.toInstant();
    }

    public BackupRun backUp(UUID databaseId, String authorization) {
        DatabaseTarget target = databases.find(databaseId, authorization);
        requireSupported(target);
        return start(target.withPermit(databases.askPermit(target, authorization)), false);
    }

    private BackupRun start(DatabaseTarget target, boolean scheduled) {
        BackupRun run;
        synchronized (lockOf(target.databaseId())) {
            requireIdle(target.databaseId());
            run = BackupRun.start(target, scheduled, clock.instant());
            store.save(run);
        }
        try {
            databases.startJob(target, jobOf(run, false), false, storage.uploadLink(run.file()));
        } catch (RuntimeException ex) {
            run.end(RunStatus.FAILED, null, messageOf(ex), clock.instant());
            store.save(run);
            if (!scheduled) {
                throw ex;
            }
        }
        return run;
    }

    public BackupRun restore(UUID databaseId, UUID runId, String authorization) {
        DatabaseTarget target = databases.find(databaseId, authorization);
        target = target.withPermit(databases.askPermit(target, authorization));
        BackupRun run;
        synchronized (lockOf(databaseId)) {
            run = requireRun(databaseId, runId);
            requireIdle(databaseId);
            if (run.getStatus() != RunStatus.SUCCEEDED || storage.size(run.file()).isEmpty()) {
                throw new BackupException(Reason.CONFLICT, "This backup has no file to restore.");
            }
            run.setTarget(target);
            run.startRestore(clock.instant());
            store.save(run);
        }
        try {
            databases.startJob(target, jobOf(run, true), true, storage.downloadLink(run.file()));
        } catch (RuntimeException ex) {
            run.endRestore(RunStatus.FAILED, messageOf(ex), clock.instant());
            store.save(run);
            throw ex;
        }
        return run;
    }

    public BackupRun cancelRestore(UUID databaseId, UUID runId, String authorization) {
        databases.find(databaseId, authorization);
        synchronized (lockOf(databaseId)) {
            BackupRun run = requireRun(databaseId, runId);
            if (run.getRestoreStatus() != RunStatus.RUNNING) {
                throw new BackupException(Reason.CONFLICT, "This restore is not running.");
            }
            databases.stopJob(run.getTarget(), jobOf(run, true));
            run.endRestore(RunStatus.CANCELLED, "Stopped before the end. Check your data, or restore again.", clock.instant());
            store.save(run);
            return run;
        }
    }

    public void delete(UUID databaseId, UUID runId, String authorization) {
        databases.find(databaseId, authorization);
        BackupRun run = requireRun(databaseId, runId);
        if (run.isActive()) {
            throw new BackupException(Reason.CONFLICT, "This backup is still in use. Wait until it is done.");
        }
        remove(run);
    }

    public File download(UUID databaseId, UUID runId, String authorization) {
        databases.find(databaseId, authorization);
        BackupRun run = requireRun(databaseId, runId);
        long size = storage.size(run.file())
                .orElseThrow(() -> new BackupException(Reason.NOT_FOUND, "The file of this backup does not exist."));
        return new File(run.fileName(), size, storage.open(run.file()));
    }

    /** Asks every running job how it is doing. */
    public void watchJobs() {
        for (BackupRun run : store.findActiveRuns()) {
            try {
                watch(run);
            } catch (RuntimeException ex) {
                log.warn("Could not check backup {}: {}", run.getId(), ex.getMessage());
            }
        }
    }

    private void watch(BackupRun run) {
        boolean restore = run.getRestoreStatus() == RunStatus.RUNNING;
        String job = jobOf(run, restore);
        JobStatus status = databases.status(run.getTarget(), job);
        Instant now = clock.instant();
        RunStatus result;
        String message = status.message();
        Long size = null;
        switch (status.state()) {
            case SUCCEEDED -> {
                result = RunStatus.SUCCEEDED;
                if (!restore) {
                    size = storage.size(run.file()).orElse(null);
                    if (size == null || size == 0) {
                        result = RunStatus.FAILED;
                        message = "The file did not reach the storage.";
                    }
                }
            }
            case FAILED -> result = RunStatus.FAILED;
            default -> {
                Instant started = restore ? run.getRestoreStartedAt() : run.getStartedAt();
                boolean tooLate = started.plus(LONGEST_JOB).isBefore(now);
                // the job is created a moment after the run is saved
                boolean gone = status.state() == DatabasePort.JobState.MISSING && started.plusSeconds(120).isBefore(now);
                if (!tooLate && !gone) {
                    return;
                }
                result = RunStatus.FAILED;
                message = gone ? "The job on the cluster disappeared." : "The cluster did not answer for hours.";
            }
        }
        synchronized (lockOf(run.getTarget().databaseId())) {
            // it may have been cancelled while the cluster was asked
            if (store.findRun(run.getId()).filter(BackupRun::isActive).isEmpty()) {
                return;
            }
            if (restore) {
                run.endRestore(result, message, now);
            } else {
                run.end(result, size, message, now);
            }
            store.save(run);
        }
        if (status.state() != DatabasePort.JobState.MISSING) {
            databases.stopJob(run.getTarget(), job);
        }
        if (!restore && result == RunStatus.SUCCEEDED && run.isScheduled()) {
            removeOldRuns(run.getTarget().databaseId());
        }
    }

    public void runDuePlans() {
        Instant now = clock.instant();
        for (BackupPlan plan : store.findDuePlans(now)) {
            try {
                UUID databaseId = plan.getTarget().databaseId();
                if (hasFailedTooOften(plan)) {
                    // Somebody deleted the database, or has to repair something first.
                    plan.setEnabled(false);
                    plan.setNextAt(null);
                    store.save(plan);
                    continue;
                }
                plan.setNextAt(next(plan.getSchedule(), now));
                store.save(plan);
                start(plan.getTarget(), true);
            } catch (RuntimeException ex) {
                log.warn("The scheduled backup of {} did not start: {}", plan.getTarget().databaseId(), ex.getMessage());
            }
        }
    }

    private boolean hasFailedTooOften(BackupPlan plan) {
        List<BackupRun> last = store.findRuns(plan.getTarget().databaseId()).stream()
                .filter(run -> run.isScheduled() && run.getStartedAt().isAfter(plan.getSavedAt()))
                .limit(MAX_FAILURES).toList();
        return last.size() == MAX_FAILURES && last.stream().allMatch(run -> run.getStatus() == RunStatus.FAILED);
    }

    private void removeOldRuns(UUID databaseId) {
        int keep = store.findPlan(databaseId).map(BackupPlan::getKeep).orElse(MAX_KEEP);
        store.findRuns(databaseId).stream()
                .filter(run -> run.isScheduled() && run.getStatus() == RunStatus.SUCCEEDED && !run.isActive())
                .skip(keep)
                .forEach(this::remove);
    }

    private void remove(BackupRun run) {
        storage.delete(run.file());
        store.delete(run);
    }

    private BackupRun requireRun(UUID databaseId, UUID runId) {
        return store.findRun(runId).filter(run -> run.getTarget().databaseId().equals(databaseId))
                .orElseThrow(() -> new BackupException(Reason.NOT_FOUND, "This backup was not found."));
    }

    private void requireIdle(UUID databaseId) {
        if (store.findRuns(databaseId).stream().anyMatch(BackupRun::isActive)) {
            throw new BackupException(Reason.CONFLICT, "Another backup or restore of this database is running. Wait until it is done.");
        }
    }

    private static void requireSupported(DatabaseTarget target) {
        if (!BackupRun.supports(target.engine())) {
            throw new BackupException(Reason.INVALID, "A8S cannot back up this type of database yet.");
        }
    }

    private Object lockOf(UUID databaseId) {
        return locks.computeIfAbsent(databaseId, id -> new Object());
    }

    private static String jobOf(BackupRun run, boolean restore) {
        return restore ? "a8s-restore-" + run.getRestoreId().toString().replace("-", "")
                : "a8s-backup-" + run.getId().toString().replace("-", "");
    }

    private static String messageOf(RuntimeException ex) {
        return ex instanceof BackupException ? ex.getMessage() : "The backup storage or the cluster cannot be reached right now.";
    }
}

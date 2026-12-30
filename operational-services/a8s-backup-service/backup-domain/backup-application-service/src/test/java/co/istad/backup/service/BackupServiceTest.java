package co.istad.backup.service;

import co.istad.backup.domain.BackupPlan;
import co.istad.backup.domain.BackupRun;
import co.istad.backup.domain.DatabaseTarget;
import co.istad.backup.domain.RunStatus;
import co.istad.backup.service.port.BackupStorePort;
import co.istad.backup.service.port.DatabasePort;
import co.istad.backup.service.port.StoragePort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BackupServiceTest {

    private static final String OWNER = "Bearer owner";
    private final UUID id = UUID.randomUUID();
    private DatabaseTarget database =
            new DatabaseTarget(id, UUID.randomUUID(), "shop", "MYSQL", UUID.randomUUID(), "ws", "shop-0", null);

    /** 01:50 in Phnom Penh. */
    private Instant now = Instant.parse("2026-12-30T18:50:00Z");
    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    private final Map<UUID, BackupRun> runs = new LinkedHashMap<>();
    private final Map<UUID, BackupPlan> plans = new HashMap<>();
    private final Map<String, Long> files = new HashMap<>();
    private final Map<String, DatabasePort.JobStatus> jobs = new LinkedHashMap<>();
    private final List<String> stopped = new ArrayList<>();
    private String refusal;
    private BackupService service;

    @BeforeEach
    void setUp() {
        service = new BackupService(new BackupStorePort() {
            @Override public void save(BackupRun run) { runs.put(run.getId(), run); }
            @Override public Optional<BackupRun> findRun(UUID run) { return Optional.ofNullable(runs.get(run)); }
            @Override public List<BackupRun> findRuns(UUID databaseId) { return new ArrayList<>(runs.values()).reversed(); }
            @Override public List<BackupRun> findActiveRuns() { return runs.values().stream().filter(BackupRun::isActive).toList(); }
            @Override public void delete(BackupRun run) { runs.remove(run.getId()); }
            @Override public void save(BackupPlan plan) { plans.put(plan.getTarget().databaseId(), plan); }
            @Override public Optional<BackupPlan> findPlan(UUID databaseId) { return Optional.ofNullable(plans.get(databaseId)); }
            @Override public List<BackupPlan> findDuePlans(Instant at) {
                return plans.values().stream().filter(plan -> plan.isEnabled() && !plan.getNextAt().isAfter(at)).toList();
            }
        }, new StoragePort() {
            @Override public String uploadLink(String file) { return "put:" + file; }
            @Override public String downloadLink(String file) { return "get:" + file; }
            @Override public Optional<Long> size(String file) { return Optional.ofNullable(files.get(file)); }
            @Override public InputStream open(String file) { return new ByteArrayInputStream(new byte[0]); }
            @Override public void delete(String file) { files.remove(file); }
        }, new DatabasePort() {
            @Override public DatabaseTarget find(UUID databaseId, String authorization) {
                if (!OWNER.equals(authorization)) {
                    throw new BackupException(BackupException.Reason.FORBIDDEN, "no");
                }
                return database;
            }
            @Override public String askPermit(DatabaseTarget target, String authorization) { return "permit"; }
            @Override public void startJob(DatabaseTarget target, String name, boolean restore, String link) {
                assertEquals("permit", target.permit());
                assertTrue(link.startsWith(restore ? "get:" : "put:"));
                if (refusal != null) {
                    throw new BackupException(BackupException.Reason.CONFLICT, refusal);
                }
                jobs.put(name, new JobStatus(JobState.RUNNING, ""));
            }
            @Override public JobStatus status(DatabaseTarget target, String name) {
                return jobs.getOrDefault(name, new JobStatus(JobState.MISSING, ""));
            }
            @Override public void stopJob(DatabaseTarget target, String name) { stopped.add(name); }
        }, ZoneId.of("Asia/Phnom_Penh"), clock);
    }

    private void end(DatabasePort.JobState state, String message, BackupRun run, long size) {
        jobs.replaceAll((name, status) -> new DatabasePort.JobStatus(state, message));
        if (size > 0) {
            files.put(run.file(), size);
        }
        service.watchJobs();
    }

    private BackupRun finishedBackup() {
        BackupRun run = service.backUp(id, OWNER);
        end(DatabasePort.JobState.SUCCEEDED, "", run, 42);
        jobs.clear();
        return run;
    }

    private static void refused(BackupException.Reason reason, org.junit.jupiter.api.function.Executable action) {
        assertEquals(reason, assertThrows(BackupException.class, action).getReason());
    }

    @Test
    void aBackupCountsOnlyOnceItsFileIsThere() {
        BackupRun run = service.backUp(id, OWNER);
        service.watchJobs();
        assertEquals(RunStatus.RUNNING, run.getStatus());
        end(DatabasePort.JobState.SUCCEEDED, "", run, 42);
        assertEquals(RunStatus.SUCCEEDED, run.getStatus());
        assertEquals(42, run.getSizeBytes());
        assertEquals(1, stopped.size());
        assertEquals("shop-2026-12-30-1850Z.sql.gz", service.download(id, run.getId(), OWNER).name());

        jobs.clear();
        BackupRun lost = service.backUp(id, OWNER);
        end(DatabasePort.JobState.SUCCEEDED, "", lost, 0);
        assertEquals(RunStatus.FAILED, lost.getStatus());
    }

    @Test
    void saysWhyItFailed() {
        BackupRun run = service.backUp(id, OWNER);
        end(DatabasePort.JobState.FAILED, "Access denied", run, 0);
        assertEquals("Access denied", run.getMessage());

        jobs.clear();
        refusal = "The database does not run on the cluster.";
        refused(BackupException.Reason.CONFLICT, () -> service.backUp(id, OWNER));
        assertEquals(refusal, service.overview(id, OWNER).runs().getFirst().getMessage());
    }

    @Test
    void waitsForAClusterButNotForAJobThatIsGone() {
        BackupRun run = service.backUp(id, OWNER);
        end(DatabasePort.JobState.UNREACHABLE, "", run, 0);
        now = now.plus(1, ChronoUnit.HOURS);
        service.watchJobs();
        assertEquals(RunStatus.RUNNING, run.getStatus());
        jobs.clear();
        service.watchJobs();
        assertEquals(RunStatus.FAILED, run.getStatus());
    }

    @Test
    void doesOneThingAtATime() {
        BackupRun done = finishedBackup();
        service.restore(id, done.getId(), OWNER);
        refused(BackupException.Reason.CONFLICT, () -> service.backUp(id, OWNER));
        refused(BackupException.Reason.CONFLICT, () -> service.restore(id, done.getId(), OWNER));
        refused(BackupException.Reason.CONFLICT, () -> service.delete(id, done.getId(), OWNER));

        service.cancelRestore(id, done.getId(), OWNER);
        assertEquals(RunStatus.CANCELLED, done.getRestoreStatus());
        assertEquals(RunStatus.SUCCEEDED, done.getStatus());
        jobs.clear();
        service.restore(id, done.getId(), OWNER);
        end(DatabasePort.JobState.SUCCEEDED, "", done, 0);
        assertEquals(RunStatus.SUCCEEDED, done.getRestoreStatus());
        service.delete(id, done.getId(), OWNER);
        assertTrue(files.isEmpty() && runs.isEmpty());
    }

    @Test
    void restoresOnlyFilesThatExistAndBelongToTheDatabase() {
        BackupRun done = finishedBackup();
        files.clear();
        refused(BackupException.Reason.CONFLICT, () -> service.restore(id, done.getId(), OWNER));
        refused(BackupException.Reason.NOT_FOUND, () -> service.download(id, done.getId(), OWNER));
        refused(BackupException.Reason.NOT_FOUND, () -> service.restore(id, UUID.randomUUID(), OWNER));
        database = new DatabaseTarget(UUID.randomUUID(), database.workspaceId(), "other", "MYSQL", database.clusterId(), "ws", "other-0", null);
        refused(BackupException.Reason.NOT_FOUND, () -> service.delete(database.databaseId(), done.getId(), OWNER));
    }

    @Test
    void asksWhoIsCalling() {
        BackupRun done = finishedBackup();
        for (org.junit.jupiter.api.function.Executable action : List.<org.junit.jupiter.api.function.Executable>of(
                () -> service.overview(id, "x"), () -> service.backUp(id, "x"), () -> service.restore(id, done.getId(), "x"),
                () -> service.cancelRestore(id, done.getId(), "x"), () -> service.delete(id, done.getId(), "x"),
                () -> service.download(id, done.getId(), "x"), () -> service.savePlan(id, true, "0 2 * * *", null, 5, "x"))) {
            refused(BackupException.Reason.FORBIDDEN, action);
        }
    }

    @Test
    void runsOnTimeWithoutItsOwnerAndKeepsTheNewest() {
        BackupRun byHand = finishedBackup();
        assertEquals(Instant.parse("2026-12-30T19:00:00Z"), service.savePlan(id, true, "0 2 */1 * *", null, 2, OWNER).plan().getNextAt());
        service.runDuePlans();
        assertEquals(1, runs.size(), "it is not two o'clock yet");
        for (int day = 0; day < 4; day++) {
            now = plans.get(id).getNextAt().plusSeconds(10);
            service.runDuePlans();
            service.runDuePlans();
            end(DatabasePort.JobState.SUCCEEDED, "", runs.values().stream().filter(BackupRun::isActive).findFirst().orElseThrow(), 7);
            jobs.clear();
        }
        assertEquals(3, runs.size());
        assertTrue(runs.containsKey(byHand.getId()), "nobody asked to delete this one");
        assertEquals(3, files.size());
    }

    @Test
    void stopsAfterThreeFailuresUntilItIsSavedAgain() {
        service.savePlan(id, true, "0 * * * *", null, 5, OWNER);
        refusal = "The database does not run on the cluster.";
        for (int i = 0; i < 6; i++) {
            now = now.plus(1, ChronoUnit.HOURS);
            service.runDuePlans();
        }
        assertEquals(3, runs.size());
        assertFalse(plans.get(id).isEnabled());

        refusal = null;
        service.savePlan(id, true, "0 * * * *", null, 5, OWNER);
        now = now.plus(1, ChronoUnit.HOURS);
        service.runDuePlans();
        assertTrue(runs.values().stream().anyMatch(BackupRun::isActive));
    }

    @Test
    void refusesWhatItCannotDo() {
        for (String wrong : List.of("* * * * *", "*/2 * * * *", "nonsense", "0 0 31 2 *")) {
            refused(BackupException.Reason.INVALID, () -> service.savePlan(id, true, wrong, null, 5, OWNER));
        }
        refused(BackupException.Reason.INVALID, () -> service.savePlan(id, true, "0 2 * * *", null, 0, OWNER));
        assertFalse(service.savePlan(id, true, " ", null, 5, OWNER).plan().isEnabled());
        Instant later = now.plus(10, ChronoUnit.DAYS);
        assertTrue(service.savePlan(id, true, "0 2 * * *", later, 5, OWNER).plan().getNextAt().isAfter(later));
        database = new DatabaseTarget(id, database.workspaceId(), "shop", "ORACLE", database.clusterId(), "ws", "shop-0", null);
        refused(BackupException.Reason.INVALID, () -> service.backUp(id, OWNER));
    }
}

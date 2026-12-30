package co.istad.backup.domain;

import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;

/** One backup, and the last time it was restored. */
@Getter
@Setter
public class BackupRun {

    /** The databases A8S can back up, and how their files end. */
    private static final Map<String, String> ENDINGS =
            Map.of("POSTGRESQL", ".dump", "MYSQL", ".sql.gz", "MONGODB", ".archive.gz", "REDIS", ".rdb");

    private UUID id;
    private DatabaseTarget target;
    private boolean scheduled;
    private RunStatus status;
    private Long sizeBytes;
    private Instant startedAt;
    private Instant completedAt;
    private String message;
    /** Changes with every restore; null when it was never restored. */
    private UUID restoreId;
    private RunStatus restoreStatus;
    private Instant restoreStartedAt;
    private Instant restoreCompletedAt;
    private String restoreMessage;

    public static BackupRun start(DatabaseTarget target, boolean scheduled, Instant now) {
        BackupRun run = new BackupRun();
        run.id = UUID.randomUUID();
        run.target = target;
        run.scheduled = scheduled;
        run.status = RunStatus.RUNNING;
        run.startedAt = now;
        return run;
    }

    public void end(RunStatus result, Long size, String text, Instant now) {
        status = result;
        sizeBytes = size;
        message = text;
        completedAt = now;
    }

    public void startRestore(Instant now) {
        restoreId = UUID.randomUUID();
        restoreStatus = RunStatus.RUNNING;
        restoreStartedAt = now;
        restoreCompletedAt = null;
        restoreMessage = null;
    }

    public void endRestore(RunStatus result, String text, Instant now) {
        restoreStatus = result;
        restoreMessage = text;
        restoreCompletedAt = now;
    }

    public boolean isActive() {
        return status == RunStatus.RUNNING || restoreStatus == RunStatus.RUNNING;
    }

    /** For the user, e.g. shop-2026-12-30-0807Z.dump; the Z means world time (UTC). */
    public String fileName() {
        return target.name() + "-" + DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm").withZone(ZoneOffset.UTC).format(startedAt)
                + "Z" + ENDINGS.getOrDefault(target.engine(), "");
    }

    public static boolean supports(String engine) {
        return ENDINGS.containsKey(engine);
    }

    /** Where the file is in the storage. */
    public String file() {
        return target.workspaceId() + "/" + target.databaseId() + "/" + id;
    }
}

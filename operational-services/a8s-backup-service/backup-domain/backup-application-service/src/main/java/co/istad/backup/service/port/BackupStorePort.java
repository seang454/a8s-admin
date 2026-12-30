package co.istad.backup.service.port;

import co.istad.backup.domain.BackupPlan;
import co.istad.backup.domain.BackupRun;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface BackupStorePort {

    void save(BackupRun run);

    Optional<BackupRun> findRun(UUID id);

    /** Newest first. */
    List<BackupRun> findRuns(UUID databaseId);

    List<BackupRun> findActiveRuns();

    void delete(BackupRun run);

    void save(BackupPlan plan);

    Optional<BackupPlan> findPlan(UUID databaseId);

    List<BackupPlan> findDuePlans(Instant now);
}

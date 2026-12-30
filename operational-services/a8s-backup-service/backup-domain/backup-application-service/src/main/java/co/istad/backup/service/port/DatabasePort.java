package co.istad.backup.service.port;

import co.istad.backup.domain.DatabaseTarget;

import java.util.UUID;

/** The databases of A8S and the jobs on their clusters. */
public interface DatabasePort {

    enum JobState { RUNNING, SUCCEEDED, FAILED, MISSING, UNREACHABLE }

    record JobStatus(JobState state, String message) {}

    /** @throws co.istad.backup.service.BackupException when the caller has no such database */
    DatabaseTarget find(UUID databaseId, String authorization);

    String askPermit(DatabaseTarget target, String authorization);

    void startJob(DatabaseTarget target, String name, boolean restore, String link);

    JobStatus status(DatabaseTarget target, String name);

    void stopJob(DatabaseTarget target, String name);
}

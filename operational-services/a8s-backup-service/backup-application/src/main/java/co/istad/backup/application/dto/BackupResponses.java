package co.istad.backup.application.dto;

import co.istad.backup.domain.BackupPlan;
import co.istad.backup.domain.BackupRun;
import co.istad.backup.domain.RunStatus;
import co.istad.backup.service.BackupService.Overview;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The names are those of the website. */
public final class BackupResponses {

    private BackupResponses() {}

    public record Run(
            UUID id, String triggerType, String backupType, String filePath, Long fileSizeBytes, String status,
            Instant startedAt, Instant completedAt, String message,
            String restoreStatus, Instant restoreStartedAt, Instant restoreCompletedAt, String restoreMessage
    ) {
        public static Run of(BackupRun run) {
            return new Run(run.getId(), run.isScheduled() ? "SCHEDULED" : "MANUAL", "FULL",
                    run.getStatus() == RunStatus.SUCCEEDED ? run.fileName() : null, run.getSizeBytes(), run.getStatus().name(),
                    run.getStartedAt(), run.getCompletedAt(), run.getMessage(),
                    run.getRestoreStatus() == null ? null : run.getRestoreStatus().name(),
                    run.getRestoreStartedAt(), run.getRestoreCompletedAt(), run.getRestoreMessage());
        }
    }

    public record Settings(
            UUID deploymentId, boolean enabled, String destinationPath, String credentialSecret, String retentionPolicy,
            String schedule, Instant scheduleStartAt, Instant lastBackupAt, String lastBackupStatus, String lastBackupMessage,
            Instant nextScheduledAt, List<Run> recentBackups
    ) {
        public static Settings of(Overview overview) {
            BackupPlan plan = overview.plan();
            BackupRun last = overview.runs().isEmpty() ? null : overview.runs().getFirst();
            return new Settings(plan.getTarget().databaseId(), plan.isEnabled(), null, null, String.valueOf(plan.getKeep()),
                    plan.getSchedule(), plan.getStartAt(),
                    last == null ? null : last.getStartedAt(), last == null ? null : last.getStatus().name(),
                    last == null ? null : last.getMessage(), plan.getNextAt(), overview.runs().stream().map(Run::of).toList());
        }
    }

    public record Started(UUID deploymentId, String status, String message, Run backup) {}

    public record Restore(UUID deploymentId, UUID backupRunId, String status, String message, Instant restoredAt) {}
}

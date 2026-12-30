package co.istad.backup.dataaccess.entity;

import co.istad.backup.domain.BackupRun;
import co.istad.backup.domain.RunStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "backup_runs")
@Getter
@NoArgsConstructor
public class BackupRunEntity {

    @Id
    private UUID id;
    @Column(name = "database_id", nullable = false)
    private UUID databaseId;
    @Embedded
    private TargetColumns target;
    @Column(name = "scheduled", nullable = false)
    private boolean scheduled;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private RunStatus status;
    @Column(name = "size_bytes")
    private Long sizeBytes;
    @Column(name = "started_at", nullable = false)
    private Instant startedAt;
    @Column(name = "completed_at")
    private Instant completedAt;
    @Column(name = "message", length = 1000)
    private String message;
    @Column(name = "restore_id")
    private UUID restoreId;
    @Enumerated(EnumType.STRING)
    @Column(name = "restore_status", length = 20)
    private RunStatus restoreStatus;
    @Column(name = "restore_started_at")
    private Instant restoreStartedAt;
    @Column(name = "restore_completed_at")
    private Instant restoreCompletedAt;
    @Column(name = "restore_message", length = 1000)
    private String restoreMessage;

    public static BackupRunEntity of(BackupRun run) {
        BackupRunEntity entity = new BackupRunEntity();
        entity.id = run.getId();
        entity.databaseId = run.getTarget().databaseId();
        entity.target = TargetColumns.of(run.getTarget());
        entity.scheduled = run.isScheduled();
        entity.status = run.getStatus();
        entity.sizeBytes = run.getSizeBytes();
        entity.startedAt = run.getStartedAt();
        entity.completedAt = run.getCompletedAt();
        entity.message = run.getMessage();
        entity.restoreId = run.getRestoreId();
        entity.restoreStatus = run.getRestoreStatus();
        entity.restoreStartedAt = run.getRestoreStartedAt();
        entity.restoreCompletedAt = run.getRestoreCompletedAt();
        entity.restoreMessage = run.getRestoreMessage();
        return entity;
    }

    public BackupRun toRun() {
        BackupRun run = new BackupRun();
        run.setId(id);
        run.setTarget(target.toTarget(databaseId));
        run.setScheduled(scheduled);
        run.setStatus(status);
        run.setSizeBytes(sizeBytes);
        run.setStartedAt(startedAt);
        run.setCompletedAt(completedAt);
        run.setMessage(message);
        run.setRestoreId(restoreId);
        run.setRestoreStatus(restoreStatus);
        run.setRestoreStartedAt(restoreStartedAt);
        run.setRestoreCompletedAt(restoreCompletedAt);
        run.setRestoreMessage(restoreMessage);
        return run;
    }
}

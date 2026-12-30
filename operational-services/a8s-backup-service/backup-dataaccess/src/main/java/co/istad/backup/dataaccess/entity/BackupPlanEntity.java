package co.istad.backup.dataaccess.entity;

import co.istad.backup.domain.BackupPlan;
import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "backup_plans")
@Getter
@NoArgsConstructor
public class BackupPlanEntity {

    @Id
    @Column(name = "database_id")
    private UUID databaseId;
    @Embedded
    private TargetColumns target;
    @Column(name = "enabled", nullable = false)
    private boolean enabled;
    @Column(name = "schedule", length = 100)
    private String schedule;
    @Column(name = "start_at")
    private Instant startAt;
    @Column(name = "keep_runs", nullable = false)
    private int keep;
    @Column(name = "next_at")
    private Instant nextAt;
    @Column(name = "saved_at", nullable = false)
    private Instant savedAt;

    public static BackupPlanEntity of(BackupPlan plan) {
        BackupPlanEntity entity = new BackupPlanEntity();
        entity.databaseId = plan.getTarget().databaseId();
        entity.target = TargetColumns.of(plan.getTarget());
        entity.enabled = plan.isEnabled();
        entity.schedule = plan.getSchedule();
        entity.startAt = plan.getStartAt();
        entity.keep = plan.getKeep();
        entity.nextAt = plan.getNextAt();
        entity.savedAt = plan.getSavedAt();
        return entity;
    }

    public BackupPlan toPlan() {
        BackupPlan plan = new BackupPlan();
        plan.setTarget(target.toTarget(databaseId));
        plan.setEnabled(enabled);
        plan.setSchedule(schedule);
        plan.setStartAt(startAt);
        plan.setKeep(keep);
        plan.setNextAt(nextAt);
        plan.setSavedAt(savedAt);
        return plan;
    }
}

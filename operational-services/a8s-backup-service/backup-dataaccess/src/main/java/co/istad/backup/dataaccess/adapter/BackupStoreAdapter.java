package co.istad.backup.dataaccess.adapter;

import co.istad.backup.dataaccess.entity.BackupPlanEntity;
import co.istad.backup.dataaccess.entity.BackupRunEntity;
import co.istad.backup.dataaccess.repository.BackupPlanRepository;
import co.istad.backup.dataaccess.repository.BackupRunRepository;
import co.istad.backup.domain.BackupPlan;
import co.istad.backup.domain.BackupRun;
import co.istad.backup.domain.RunStatus;
import co.istad.backup.service.port.BackupStorePort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class BackupStoreAdapter implements BackupStorePort {

    private final BackupRunRepository runs;
    private final BackupPlanRepository plans;

    @Override
    public void save(BackupRun run) {
        runs.save(BackupRunEntity.of(run));
    }

    @Override
    public Optional<BackupRun> findRun(UUID id) {
        return runs.findById(id).map(BackupRunEntity::toRun);
    }

    @Override
    public List<BackupRun> findRuns(UUID databaseId) {
        return runs.findAllByDatabaseIdOrderByStartedAtDesc(databaseId).stream().map(BackupRunEntity::toRun).toList();
    }

    @Override
    public List<BackupRun> findActiveRuns() {
        return runs.findAllByStatusOrRestoreStatus(RunStatus.RUNNING, RunStatus.RUNNING).stream().map(BackupRunEntity::toRun).toList();
    }

    @Override
    public void delete(BackupRun run) {
        runs.deleteById(run.getId());
    }

    @Override
    public void save(BackupPlan plan) {
        plans.save(BackupPlanEntity.of(plan));
    }

    @Override
    public Optional<BackupPlan> findPlan(UUID databaseId) {
        return plans.findById(databaseId).map(BackupPlanEntity::toPlan);
    }

    @Override
    public List<BackupPlan> findDuePlans(Instant now) {
        return plans.findAllByEnabledTrueAndNextAtLessThanEqual(now).stream().map(BackupPlanEntity::toPlan).toList();
    }
}

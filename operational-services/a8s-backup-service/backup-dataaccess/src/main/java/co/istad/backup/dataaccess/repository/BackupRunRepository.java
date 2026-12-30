package co.istad.backup.dataaccess.repository;

import co.istad.backup.dataaccess.entity.BackupRunEntity;
import co.istad.backup.domain.RunStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface BackupRunRepository extends JpaRepository<BackupRunEntity, UUID> {

    List<BackupRunEntity> findAllByDatabaseIdOrderByStartedAtDesc(UUID databaseId);

    List<BackupRunEntity> findAllByStatusOrRestoreStatus(RunStatus status, RunStatus restoreStatus);
}

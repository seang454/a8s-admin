package co.istad.backup.dataaccess.repository;

import co.istad.backup.dataaccess.entity.BackupPlanEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface BackupPlanRepository extends JpaRepository<BackupPlanEntity, UUID> {

    List<BackupPlanEntity> findAllByEnabledTrueAndNextAtLessThanEqual(Instant now);
}

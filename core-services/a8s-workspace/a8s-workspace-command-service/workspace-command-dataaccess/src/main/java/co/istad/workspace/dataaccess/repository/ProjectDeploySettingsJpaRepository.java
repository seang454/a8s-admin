package co.istad.workspace.dataaccess.repository;

import co.istad.workspace.dataaccess.entity.ProjectDeploySettingsJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface ProjectDeploySettingsJpaRepository extends JpaRepository<ProjectDeploySettingsJpaEntity, UUID> {
}

package co.istad.workspace.dataaccess.adapter;

import co.istad.workspace.dataaccess.entity.ProjectDeploySettingsJpaEntity;
import co.istad.workspace.dataaccess.repository.ProjectDeploySettingsJpaRepository;
import co.istad.workspace.service.port.output.ProjectDeploySettingsPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class ProjectDeploySettingsAdapter implements ProjectDeploySettingsPort {

    private final ProjectDeploySettingsJpaRepository repository;

    @Override
    public Optional<String> find(UUID projectId) {
        return repository.findById(projectId).map(ProjectDeploySettingsJpaEntity::getEncryptedSettings);
    }

    @Override
    public void save(UUID projectId, String encryptedSettings) {
        repository.save(new ProjectDeploySettingsJpaEntity(projectId, encryptedSettings, Instant.now()));
    }

    @Override
    public void delete(UUID projectId) {
        repository.deleteById(projectId);
    }
}

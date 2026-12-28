package co.istad.workspace.service.port.output;

import java.util.Optional;
import java.util.UUID;

/** What a project was deployed with, already encrypted. */
public interface ProjectDeploySettingsPort {
    Optional<String> find(UUID projectId);
    void save(UUID projectId, String encryptedSettings);
    void delete(UUID projectId);
}

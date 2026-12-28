package co.istad.workspace.application.service;

import co.istad.workspace.service.port.output.ProjectDeploySettingsPort;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

/** Keeps what a project was deployed with, so that it can be deployed again the same way. */
@Service
@RequiredArgsConstructor
public class ProjectDeploySettingsService {

    private final ProjectDeploySettingsPort port;
    private final SettingsEncryptor encryptor;
    private final ObjectMapper objectMapper;

    public Optional<ProjectDeploySettings> find(UUID projectId) {
        return port.find(projectId).map(encrypted -> {
            try {
                return objectMapper.readValue(encryptor.decrypt(encrypted, projectId.toString()), ProjectDeploySettings.class);
            } catch (Exception ex) {
                // Not treated as "no settings": the next save would then overwrite them for good.
                throw new IllegalStateException("The saved settings of project " + projectId + " cannot be read.", ex);
            }
        });
    }

    public void save(UUID projectId, ProjectDeploySettings settings) {
        try {
            port.save(projectId, encryptor.encrypt(objectMapper.writeValueAsString(settings), projectId.toString()));
        } catch (Exception ex) {
            throw new IllegalStateException("The settings of project " + projectId + " cannot be saved.", ex);
        }
    }

    public void delete(UUID projectId) {
        port.delete(projectId);
    }
}

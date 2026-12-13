package co.istad.workspace.service.port.input;

import java.util.UUID;

/**
 * Updates a project's lifecycle status (e.g. DEPLOYING, DEPLOYED, FAILED)
 * via Axon CQRS and the project repository.
 */
public interface UpdateProjectStatusUseCase {
    void updateProjectStatus(UUID projectId, String status, String deployUrl);
}

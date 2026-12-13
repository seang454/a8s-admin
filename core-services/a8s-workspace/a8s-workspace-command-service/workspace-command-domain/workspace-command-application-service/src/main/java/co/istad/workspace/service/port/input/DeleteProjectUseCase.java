package co.istad.workspace.service.port.input;

import java.util.UUID;

/**
 * Compensating action port used by the Workspace deployment Saga to remove
 * an uncommitted project when downstream orchestration fails.
 */
public interface DeleteProjectUseCase {
    void deleteProject(UUID projectId);
}

package co.istad.orchestrator.service.port.output;

import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;

import java.util.UUID;

public interface PipelineEventPublisherPort {
    void publishPipelineTriggered(DeploymentPipelineAggregate pipeline);
    void publishPipelineCompleted(DeploymentPipelineAggregate pipeline);
    void publishProjectCleanupFailed(UUID projectId, String ownerId, String projectName, String reason);
}

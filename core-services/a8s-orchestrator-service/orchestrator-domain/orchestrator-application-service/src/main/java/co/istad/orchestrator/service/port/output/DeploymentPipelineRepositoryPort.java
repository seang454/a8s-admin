package co.istad.orchestrator.service.port.output;

import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DeploymentPipelineRepositoryPort {
    DeploymentPipelineAggregate save(DeploymentPipelineAggregate aggregate);
    Optional<DeploymentPipelineAggregate> findById(UUID id);
    List<DeploymentPipelineAggregate> findAllByProjectId(UUID projectId);
    List<DeploymentPipelineAggregate> findAllByProjectIdOrderByCreatedAtDesc(UUID projectId);
    Optional<DeploymentPipelineAggregate> findByJobAndQueueItemId(String jenkinsJobName, Integer queueItemId);
    List<DeploymentPipelineAggregate> findAllByClusterId(UUID clusterId);
    void deleteById(UUID id);
}

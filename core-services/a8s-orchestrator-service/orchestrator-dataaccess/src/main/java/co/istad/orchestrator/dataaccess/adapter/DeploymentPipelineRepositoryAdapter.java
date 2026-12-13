package co.istad.orchestrator.dataaccess.adapter;


import lombok.RequiredArgsConstructor;
import co.istad.orchestrator.dataaccess.entity.DeploymentPipelineJpaEntity;
import co.istad.orchestrator.dataaccess.mapper.DeploymentPipelineDataAccessMapper;
import co.istad.orchestrator.dataaccess.repository.DeploymentPipelineJpaRepository;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class DeploymentPipelineRepositoryAdapter implements DeploymentPipelineRepositoryPort {

    private final DeploymentPipelineJpaRepository repository;
    private final DeploymentPipelineDataAccessMapper mapper;

    

    @Override
    public DeploymentPipelineAggregate save(DeploymentPipelineAggregate aggregate) {
        DeploymentPipelineJpaEntity entity = mapper.toEntity(aggregate);
        DeploymentPipelineJpaEntity saved = repository.save(entity);
        return mapper.toDomain(saved);
    }

    @Override
    public Optional<DeploymentPipelineAggregate> findById(UUID id) {
        return repository.findById(id).map(mapper::toDomain);
    }

    @Override
    public List<DeploymentPipelineAggregate> findAllByProjectId(UUID projectId) {
        return repository.findAllByProjectId(projectId)
                .stream()
                .map(mapper::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public List<DeploymentPipelineAggregate> findAllByProjectIdOrderByCreatedAtDesc(UUID projectId) {
        return repository.findAllByProjectIdOrderByCreatedAtDesc(projectId)
                .stream()
                .map(mapper::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public Optional<DeploymentPipelineAggregate> findByJobAndQueueItemId(String jenkinsJobName, Integer queueItemId) {
        return repository.findFirstByJenkinsJobNameAndQueueItemIdOrderByCreatedAtDesc(jenkinsJobName, queueItemId)
                .map(mapper::toDomain);
    }

    @Override
    public List<DeploymentPipelineAggregate> findAllByClusterId(UUID clusterId) {
        return repository.findAllByClusterId(clusterId)
                .stream()
                .map(mapper::toDomain)
                .collect(Collectors.toList());
    }

    @Override
    public void deleteById(UUID id) {
        repository.deleteById(id);
    }
}

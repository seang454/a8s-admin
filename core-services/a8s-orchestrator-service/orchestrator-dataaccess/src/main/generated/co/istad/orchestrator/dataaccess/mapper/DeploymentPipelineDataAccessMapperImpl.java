package co.istad.orchestrator.dataaccess.mapper;

import co.istad.orchestrator.dataaccess.entity.DeploymentPipelineJpaEntity;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.domain.enums.PipelineStage;
import co.istad.orchestrator.domain.enums.PipelineStatus;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:32:47+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class DeploymentPipelineDataAccessMapperImpl implements DeploymentPipelineDataAccessMapper {

    @Override
    public DeploymentPipelineJpaEntity toEntity(DeploymentPipelineAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        DeploymentPipelineJpaEntity.DeploymentPipelineJpaEntityBuilder deploymentPipelineJpaEntity = DeploymentPipelineJpaEntity.builder();

        deploymentPipelineJpaEntity.id( aggregate.getId() );
        deploymentPipelineJpaEntity.projectId( aggregate.getProjectId() );
        deploymentPipelineJpaEntity.clusterId( aggregate.getClusterId() );
        deploymentPipelineJpaEntity.pipelineName( aggregate.getPipelineName() );
        deploymentPipelineJpaEntity.gitCommitHash( aggregate.getGitCommitHash() );
        deploymentPipelineJpaEntity.containerImageTag( aggregate.getContainerImageTag() );
        if ( aggregate.getCurrentStage() != null ) {
            deploymentPipelineJpaEntity.currentStage( aggregate.getCurrentStage().name() );
        }
        if ( aggregate.getStatus() != null ) {
            deploymentPipelineJpaEntity.status( aggregate.getStatus().name() );
        }
        deploymentPipelineJpaEntity.argoAppSyncStatus( aggregate.getArgoAppSyncStatus() );
        deploymentPipelineJpaEntity.jenkinsJobName( aggregate.getJenkinsJobName() );
        deploymentPipelineJpaEntity.queueItemId( aggregate.getQueueItemId() );
        deploymentPipelineJpaEntity.buildNumber( aggregate.getBuildNumber() );
        deploymentPipelineJpaEntity.errorMessage( aggregate.getErrorMessage() );
        deploymentPipelineJpaEntity.createdAt( aggregate.getCreatedAt() );
        deploymentPipelineJpaEntity.updatedAt( aggregate.getUpdatedAt() );

        return deploymentPipelineJpaEntity.build();
    }

    @Override
    public DeploymentPipelineAggregate toDomain(DeploymentPipelineJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        DeploymentPipelineAggregate.DeploymentPipelineAggregateBuilder<?, ?> deploymentPipelineAggregate = DeploymentPipelineAggregate.builder();

        deploymentPipelineAggregate.id( entity.getId() );
        deploymentPipelineAggregate.projectId( entity.getProjectId() );
        deploymentPipelineAggregate.clusterId( entity.getClusterId() );
        deploymentPipelineAggregate.pipelineName( entity.getPipelineName() );
        deploymentPipelineAggregate.gitCommitHash( entity.getGitCommitHash() );
        deploymentPipelineAggregate.containerImageTag( entity.getContainerImageTag() );
        if ( entity.getCurrentStage() != null ) {
            deploymentPipelineAggregate.currentStage( Enum.valueOf( PipelineStage.class, entity.getCurrentStage() ) );
        }
        if ( entity.getStatus() != null ) {
            deploymentPipelineAggregate.status( Enum.valueOf( PipelineStatus.class, entity.getStatus() ) );
        }
        deploymentPipelineAggregate.argoAppSyncStatus( entity.getArgoAppSyncStatus() );
        deploymentPipelineAggregate.jenkinsJobName( entity.getJenkinsJobName() );
        deploymentPipelineAggregate.queueItemId( entity.getQueueItemId() );
        deploymentPipelineAggregate.buildNumber( entity.getBuildNumber() );
        deploymentPipelineAggregate.errorMessage( entity.getErrorMessage() );
        deploymentPipelineAggregate.createdAt( entity.getCreatedAt() );
        deploymentPipelineAggregate.updatedAt( entity.getUpdatedAt() );

        return deploymentPipelineAggregate.build();
    }
}

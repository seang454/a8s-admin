package co.istad.cluster.dataaccess.mapper;

import co.istad.cluster.dataaccess.entity.ClusterJpaEntity;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterEnvironment;
import co.istad.cluster.domain.enums.ClusterProvider;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.domain.enums.StorageProvider;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:34:43+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class ClusterDataAccessMapperImpl implements ClusterDataAccessMapper {

    @Override
    public ClusterJpaEntity toEntity(ClusterAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        ClusterJpaEntity.ClusterJpaEntityBuilder clusterJpaEntity = ClusterJpaEntity.builder();

        clusterJpaEntity.id( aggregate.getId() );
        clusterJpaEntity.workspaceId( aggregate.getWorkspaceId() );
        clusterJpaEntity.name( aggregate.getName() );
        if ( aggregate.getProvider() != null ) {
            clusterJpaEntity.provider( aggregate.getProvider().name() );
        }
        if ( aggregate.getStatus() != null ) {
            clusterJpaEntity.status( aggregate.getStatus().name() );
        }
        if ( aggregate.getEnvironment() != null ) {
            clusterJpaEntity.environment( aggregate.getEnvironment().name() );
        }
        clusterJpaEntity.apiServerEndpoint( aggregate.getApiServerEndpoint() );
        clusterJpaEntity.kubeconfigEncrypted( aggregate.getKubeconfigEncrypted() );
        clusterJpaEntity.defaultIngressDomain( aggregate.getDefaultIngressDomain() );
        if ( aggregate.getStorageProvider() != null ) {
            clusterJpaEntity.storageProvider( aggregate.getStorageProvider().name() );
        }
        clusterJpaEntity.connectionMode( aggregate.getConnectionMode() );
        clusterJpaEntity.ownershipType( aggregate.getOwnershipType() );
        clusterJpaEntity.planTierTag( aggregate.getPlanTierTag() );
        clusterJpaEntity.agentToken( aggregate.getAgentToken() );
        clusterJpaEntity.argocdAgentStatus( aggregate.getArgocdAgentStatus() );
        clusterJpaEntity.argocdAgentConnectedAt( aggregate.getArgocdAgentConnectedAt() );
        clusterJpaEntity.createdAt( aggregate.getCreatedAt() );

        return clusterJpaEntity.build();
    }

    @Override
    public ClusterAggregate toDomain(ClusterJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        ClusterAggregate.ClusterAggregateBuilder<?, ?> clusterAggregate = ClusterAggregate.builder();

        clusterAggregate.id( entity.getId() );
        clusterAggregate.workspaceId( entity.getWorkspaceId() );
        clusterAggregate.name( entity.getName() );
        if ( entity.getProvider() != null ) {
            clusterAggregate.provider( Enum.valueOf( ClusterProvider.class, entity.getProvider() ) );
        }
        if ( entity.getStatus() != null ) {
            clusterAggregate.status( Enum.valueOf( ClusterStatus.class, entity.getStatus() ) );
        }
        if ( entity.getEnvironment() != null ) {
            clusterAggregate.environment( Enum.valueOf( ClusterEnvironment.class, entity.getEnvironment() ) );
        }
        clusterAggregate.apiServerEndpoint( entity.getApiServerEndpoint() );
        clusterAggregate.kubeconfigEncrypted( entity.getKubeconfigEncrypted() );
        clusterAggregate.defaultIngressDomain( entity.getDefaultIngressDomain() );
        if ( entity.getStorageProvider() != null ) {
            clusterAggregate.storageProvider( Enum.valueOf( StorageProvider.class, entity.getStorageProvider() ) );
        }
        clusterAggregate.connectionMode( entity.getConnectionMode() );
        clusterAggregate.ownershipType( entity.getOwnershipType() );
        clusterAggregate.planTierTag( entity.getPlanTierTag() );
        clusterAggregate.agentToken( entity.getAgentToken() );
        clusterAggregate.argocdAgentStatus( entity.getArgocdAgentStatus() );
        clusterAggregate.argocdAgentConnectedAt( entity.getArgocdAgentConnectedAt() );
        clusterAggregate.createdAt( entity.getCreatedAt() );

        return clusterAggregate.build();
    }
}

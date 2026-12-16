package co.istad.workspace.dataaccess.mapper;

import co.istad.workspace.dataaccess.entity.WorkspaceJpaEntity;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.domain.enums.SubscriptionTier;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:36:50+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class WorkspaceDataAccessMapperImpl implements WorkspaceDataAccessMapper {

    @Override
    public WorkspaceJpaEntity toEntity(WorkspaceAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        WorkspaceJpaEntity.WorkspaceJpaEntityBuilder workspaceJpaEntity = WorkspaceJpaEntity.builder();

        workspaceJpaEntity.id( aggregate.getId() );
        workspaceJpaEntity.userUuid( aggregate.getUserUuid() );
        workspaceJpaEntity.name( aggregate.getName() );
        workspaceJpaEntity.namespace( aggregate.getNamespace() );
        workspaceJpaEntity.serviceAccountName( aggregate.getServiceAccountName() );
        workspaceJpaEntity.storagePvcName( aggregate.getStoragePvcName() );
        workspaceJpaEntity.kubernetesCertificateSecretName( aggregate.getKubernetesCertificateSecretName() );
        workspaceJpaEntity.kubernetesGroupName( aggregate.getKubernetesGroupName() );
        workspaceJpaEntity.kubernetesUserName( aggregate.getKubernetesUserName() );
        if ( aggregate.getPlanTier() != null ) {
            workspaceJpaEntity.planTier( aggregate.getPlanTier().name() );
        }
        workspaceJpaEntity.createdAt( aggregate.getCreatedAt() );
        workspaceJpaEntity.updatedAt( aggregate.getUpdatedAt() );

        return workspaceJpaEntity.build();
    }

    @Override
    public WorkspaceAggregate toDomain(WorkspaceJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        WorkspaceAggregate.WorkspaceAggregateBuilder<?, ?> workspaceAggregate = WorkspaceAggregate.builder();

        workspaceAggregate.id( entity.getId() );
        workspaceAggregate.userUuid( entity.getUserUuid() );
        workspaceAggregate.name( entity.getName() );
        workspaceAggregate.namespace( entity.getNamespace() );
        workspaceAggregate.serviceAccountName( entity.getServiceAccountName() );
        workspaceAggregate.storagePvcName( entity.getStoragePvcName() );
        workspaceAggregate.kubernetesCertificateSecretName( entity.getKubernetesCertificateSecretName() );
        workspaceAggregate.kubernetesGroupName( entity.getKubernetesGroupName() );
        workspaceAggregate.kubernetesUserName( entity.getKubernetesUserName() );
        if ( entity.getPlanTier() != null ) {
            workspaceAggregate.planTier( Enum.valueOf( SubscriptionTier.class, entity.getPlanTier() ) );
        }
        workspaceAggregate.createdAt( entity.getCreatedAt() );
        workspaceAggregate.updatedAt( entity.getUpdatedAt() );

        return workspaceAggregate.build();
    }
}

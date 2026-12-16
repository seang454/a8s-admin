package co.istad.workspace.dataaccess.mapper;

import co.istad.workspace.dataaccess.entity.WorkspaceSummaryJpaEntity;
import co.istad.workspace.domain.aggregate.WorkspaceSummaryProjection;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:36:41+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class WorkspaceSummaryDataAccessMapperImpl implements WorkspaceSummaryDataAccessMapper {

    @Override
    public WorkspaceSummaryJpaEntity toEntity(WorkspaceSummaryProjection projection) {
        if ( projection == null ) {
            return null;
        }

        WorkspaceSummaryJpaEntity.WorkspaceSummaryJpaEntityBuilder workspaceSummaryJpaEntity = WorkspaceSummaryJpaEntity.builder();

        workspaceSummaryJpaEntity.id( projection.getId() );
        workspaceSummaryJpaEntity.userUuid( projection.getUserUuid() );
        workspaceSummaryJpaEntity.name( projection.getName() );
        workspaceSummaryJpaEntity.namespace( projection.getNamespace() );
        workspaceSummaryJpaEntity.planTier( projection.getPlanTier() );
        workspaceSummaryJpaEntity.subscriptionStatus( projection.getSubscriptionStatus() );
        workspaceSummaryJpaEntity.activeProjectsCount( projection.getActiveProjectsCount() );
        workspaceSummaryJpaEntity.createdAt( projection.getCreatedAt() );

        return workspaceSummaryJpaEntity.build();
    }

    @Override
    public WorkspaceSummaryProjection toDomain(WorkspaceSummaryJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        WorkspaceSummaryProjection.WorkspaceSummaryProjectionBuilder<?, ?> workspaceSummaryProjection = WorkspaceSummaryProjection.builder();

        workspaceSummaryProjection.id( entity.getId() );
        workspaceSummaryProjection.userUuid( entity.getUserUuid() );
        workspaceSummaryProjection.name( entity.getName() );
        workspaceSummaryProjection.namespace( entity.getNamespace() );
        workspaceSummaryProjection.planTier( entity.getPlanTier() );
        workspaceSummaryProjection.subscriptionStatus( entity.getSubscriptionStatus() );
        workspaceSummaryProjection.activeProjectsCount( entity.getActiveProjectsCount() );
        workspaceSummaryProjection.createdAt( entity.getCreatedAt() );

        return workspaceSummaryProjection.build();
    }
}

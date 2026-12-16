package co.istad.workspace.dataaccess.mapper;

import co.istad.workspace.dataaccess.entity.ProjectJpaEntity;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:36:50+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class ProjectDataAccessMapperImpl implements ProjectDataAccessMapper {

    @Override
    public ProjectJpaEntity toEntity(ProjectAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        ProjectJpaEntity.ProjectJpaEntityBuilder projectJpaEntity = ProjectJpaEntity.builder();

        projectJpaEntity.id( aggregate.getId() );
        projectJpaEntity.workspaceId( aggregate.getWorkspaceId() );
        projectJpaEntity.userUuid( aggregate.getUserUuid() );
        projectJpaEntity.name( aggregate.getName() );
        projectJpaEntity.architectureType( aggregate.getArchitectureType() );
        projectJpaEntity.repoUrl( aggregate.getRepoUrl() );
        projectJpaEntity.repoFullName( aggregate.getRepoFullName() );
        projectJpaEntity.repoProvider( aggregate.getRepoProvider() );
        projectJpaEntity.branch( aggregate.getBranch() );
        projectJpaEntity.framework( aggregate.getFramework() );
        projectJpaEntity.appPort( aggregate.getAppPort() );
        projectJpaEntity.status( aggregate.getStatus() );
        projectJpaEntity.deployUrl( aggregate.getDeployUrl() );
        projectJpaEntity.autoDeployEnabled( aggregate.isAutoDeployEnabled() );
        projectJpaEntity.servicesConfigJson( aggregate.getServicesConfigJson() );
        projectJpaEntity.createdAt( aggregate.getCreatedAt() );
        projectJpaEntity.updatedAt( aggregate.getUpdatedAt() );

        return projectJpaEntity.build();
    }

    @Override
    public ProjectAggregate toDomain(ProjectJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        ProjectAggregate.ProjectAggregateBuilder<?, ?> projectAggregate = ProjectAggregate.builder();

        projectAggregate.id( entity.getId() );
        projectAggregate.workspaceId( entity.getWorkspaceId() );
        projectAggregate.userUuid( entity.getUserUuid() );
        projectAggregate.name( entity.getName() );
        projectAggregate.architectureType( entity.getArchitectureType() );
        projectAggregate.repoUrl( entity.getRepoUrl() );
        projectAggregate.repoFullName( entity.getRepoFullName() );
        projectAggregate.repoProvider( entity.getRepoProvider() );
        projectAggregate.branch( entity.getBranch() );
        projectAggregate.framework( entity.getFramework() );
        projectAggregate.appPort( entity.getAppPort() );
        projectAggregate.status( entity.getStatus() );
        projectAggregate.deployUrl( entity.getDeployUrl() );
        projectAggregate.autoDeployEnabled( entity.isAutoDeployEnabled() );
        projectAggregate.servicesConfigJson( entity.getServicesConfigJson() );
        projectAggregate.createdAt( entity.getCreatedAt() );
        projectAggregate.updatedAt( entity.getUpdatedAt() );

        return projectAggregate.build();
    }
}

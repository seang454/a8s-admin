package co.istad.git.dataaccess.mapper;

import co.istad.git.dataaccess.entity.GitIntegrationJpaEntity;
import co.istad.git.domain.aggregate.GitIntegrationAggregate;
import co.istad.git.domain.enums.GitProvider;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:37:02+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class GitIntegrationDataAccessMapperImpl implements GitIntegrationDataAccessMapper {

    @Override
    public GitIntegrationJpaEntity toEntity(GitIntegrationAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        GitIntegrationJpaEntity.GitIntegrationJpaEntityBuilder gitIntegrationJpaEntity = GitIntegrationJpaEntity.builder();

        gitIntegrationJpaEntity.id( aggregate.getId() );
        gitIntegrationJpaEntity.workspaceId( aggregate.getWorkspaceId() );
        gitIntegrationJpaEntity.userUuid( aggregate.getUserUuid() );
        if ( aggregate.getProvider() != null ) {
            gitIntegrationJpaEntity.provider( aggregate.getProvider().name() );
        }
        gitIntegrationJpaEntity.repositoryUrl( aggregate.getRepositoryUrl() );
        gitIntegrationJpaEntity.defaultBranch( aggregate.getDefaultBranch() );
        gitIntegrationJpaEntity.webhookSecret( aggregate.getWebhookSecret() );
        gitIntegrationJpaEntity.accessTokenEncrypted( aggregate.getAccessTokenEncrypted() );
        gitIntegrationJpaEntity.lastSyncedAt( aggregate.getLastSyncedAt() );
        gitIntegrationJpaEntity.createdAt( aggregate.getCreatedAt() );

        return gitIntegrationJpaEntity.build();
    }

    @Override
    public GitIntegrationAggregate toDomain(GitIntegrationJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        GitIntegrationAggregate.GitIntegrationAggregateBuilder<?, ?> gitIntegrationAggregate = GitIntegrationAggregate.builder();

        gitIntegrationAggregate.id( entity.getId() );
        gitIntegrationAggregate.workspaceId( entity.getWorkspaceId() );
        gitIntegrationAggregate.userUuid( entity.getUserUuid() );
        if ( entity.getProvider() != null ) {
            gitIntegrationAggregate.provider( Enum.valueOf( GitProvider.class, entity.getProvider() ) );
        }
        gitIntegrationAggregate.repositoryUrl( entity.getRepositoryUrl() );
        gitIntegrationAggregate.defaultBranch( entity.getDefaultBranch() );
        gitIntegrationAggregate.webhookSecret( entity.getWebhookSecret() );
        gitIntegrationAggregate.accessTokenEncrypted( entity.getAccessTokenEncrypted() );
        gitIntegrationAggregate.createdAt( entity.getCreatedAt() );
        gitIntegrationAggregate.lastSyncedAt( entity.getLastSyncedAt() );

        return gitIntegrationAggregate.build();
    }
}

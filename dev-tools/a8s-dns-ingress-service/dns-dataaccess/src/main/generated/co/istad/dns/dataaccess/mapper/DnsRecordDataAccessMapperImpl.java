package co.istad.dns.dataaccess.mapper;

import co.istad.dns.dataaccess.entity.DnsRecordJpaEntity;
import co.istad.dns.domain.aggregate.DnsRecordAggregate;
import co.istad.dns.domain.enums.DnsRecordType;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:34:17+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class DnsRecordDataAccessMapperImpl implements DnsRecordDataAccessMapper {

    @Override
    public DnsRecordJpaEntity toEntity(DnsRecordAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        DnsRecordJpaEntity.DnsRecordJpaEntityBuilder dnsRecordJpaEntity = DnsRecordJpaEntity.builder();

        dnsRecordJpaEntity.id( aggregate.getId() );
        dnsRecordJpaEntity.workspaceId( aggregate.getWorkspaceId() );
        dnsRecordJpaEntity.clusterId( aggregate.getClusterId() );
        dnsRecordJpaEntity.hostname( aggregate.getHostname() );
        if ( aggregate.getRecordType() != null ) {
            dnsRecordJpaEntity.recordType( aggregate.getRecordType().name() );
        }
        dnsRecordJpaEntity.targetValue( aggregate.getTargetValue() );
        dnsRecordJpaEntity.ttl( aggregate.getTtl() );
        dnsRecordJpaEntity.proxied( aggregate.isProxied() );
        dnsRecordJpaEntity.createdAt( aggregate.getCreatedAt() );

        return dnsRecordJpaEntity.build();
    }

    @Override
    public DnsRecordAggregate toDomain(DnsRecordJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        DnsRecordAggregate.DnsRecordAggregateBuilder<?, ?> dnsRecordAggregate = DnsRecordAggregate.builder();

        dnsRecordAggregate.id( entity.getId() );
        dnsRecordAggregate.workspaceId( entity.getWorkspaceId() );
        dnsRecordAggregate.clusterId( entity.getClusterId() );
        dnsRecordAggregate.hostname( entity.getHostname() );
        if ( entity.getRecordType() != null ) {
            dnsRecordAggregate.recordType( Enum.valueOf( DnsRecordType.class, entity.getRecordType() ) );
        }
        dnsRecordAggregate.targetValue( entity.getTargetValue() );
        dnsRecordAggregate.ttl( entity.getTtl() );
        dnsRecordAggregate.proxied( entity.isProxied() );
        dnsRecordAggregate.createdAt( entity.getCreatedAt() );

        return dnsRecordAggregate.build();
    }
}

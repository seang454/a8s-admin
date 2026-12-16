package co.istad.billing.dataaccess.mapper;

import co.istad.billing.dataaccess.entity.BillingAccountJpaEntity;
import co.istad.billing.domain.aggregate.BillingAccountAggregate;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:34:29+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class BillingAccountDataAccessMapperImpl implements BillingAccountDataAccessMapper {

    @Override
    public BillingAccountJpaEntity toEntity(BillingAccountAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        BillingAccountJpaEntity.BillingAccountJpaEntityBuilder billingAccountJpaEntity = BillingAccountJpaEntity.builder();

        billingAccountJpaEntity.id( aggregate.getId() );
        billingAccountJpaEntity.workspaceId( aggregate.getWorkspaceId() );
        billingAccountJpaEntity.userUuid( aggregate.getUserUuid() );
        billingAccountJpaEntity.stripeCustomerId( aggregate.getStripeCustomerId() );
        billingAccountJpaEntity.stripeSubscriptionId( aggregate.getStripeSubscriptionId() );
        billingAccountJpaEntity.tierName( aggregate.getTierName() );
        billingAccountJpaEntity.status( aggregate.getStatus() );
        billingAccountJpaEntity.currency( aggregate.getCurrency() );
        billingAccountJpaEntity.balanceCents( aggregate.getBalanceCents() );
        billingAccountJpaEntity.createdAt( aggregate.getCreatedAt() );
        billingAccountJpaEntity.updatedAt( aggregate.getUpdatedAt() );

        return billingAccountJpaEntity.build();
    }

    @Override
    public BillingAccountAggregate toDomain(BillingAccountJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        BillingAccountAggregate.BillingAccountAggregateBuilder<?, ?> billingAccountAggregate = BillingAccountAggregate.builder();

        billingAccountAggregate.id( entity.getId() );
        billingAccountAggregate.workspaceId( entity.getWorkspaceId() );
        billingAccountAggregate.userUuid( entity.getUserUuid() );
        billingAccountAggregate.stripeCustomerId( entity.getStripeCustomerId() );
        billingAccountAggregate.stripeSubscriptionId( entity.getStripeSubscriptionId() );
        billingAccountAggregate.tierName( entity.getTierName() );
        billingAccountAggregate.status( entity.getStatus() );
        billingAccountAggregate.currency( entity.getCurrency() );
        billingAccountAggregate.balanceCents( entity.getBalanceCents() );
        billingAccountAggregate.createdAt( entity.getCreatedAt() );
        billingAccountAggregate.updatedAt( entity.getUpdatedAt() );

        return billingAccountAggregate.build();
    }
}

package co.istad.notification.dataaccess.mapper;

import co.istad.notification.dataaccess.entity.NotificationJpaEntity;
import co.istad.notification.domain.aggregate.NotificationAggregate;
import co.istad.notification.domain.enums.NotificationTone;
import co.istad.notification.domain.enums.NotificationType;
import co.istad.notification.domain.valueobject.Recipient;
import java.util.UUID;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:37:13+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class NotificationDataAccessMapperImpl implements NotificationDataAccessMapper {

    @Override
    public NotificationJpaEntity toEntity(NotificationAggregate domain) {
        if ( domain == null ) {
            return null;
        }

        NotificationJpaEntity.NotificationJpaEntityBuilder notificationJpaEntity = NotificationJpaEntity.builder();

        notificationJpaEntity.userUuid( domainRecipientUserUuid( domain ) );
        notificationJpaEntity.email( domainRecipientEmail( domain ) );
        notificationJpaEntity.phoneNumber( domainRecipientPhoneNumber( domain ) );
        notificationJpaEntity.id( domain.getId() );
        notificationJpaEntity.title( domain.getTitle() );
        notificationJpaEntity.body( domain.getBody() );
        if ( domain.getTone() != null ) {
            notificationJpaEntity.tone( domain.getTone().name() );
        }
        if ( domain.getType() != null ) {
            notificationJpaEntity.type( domain.getType().name() );
        }
        notificationJpaEntity.dataJson( domain.getDataJson() );
        notificationJpaEntity.createdAt( domain.getCreatedAt() );
        notificationJpaEntity.readAt( domain.getReadAt() );

        return notificationJpaEntity.build();
    }

    @Override
    public NotificationAggregate toDomain(NotificationJpaEntity entity) {
        if ( entity == null ) {
            return null;
        }

        NotificationAggregate.NotificationAggregateBuilder<?, ?> notificationAggregate = NotificationAggregate.builder();

        notificationAggregate.recipient( notificationJpaEntityToRecipient( entity ) );
        notificationAggregate.id( entity.getId() );
        notificationAggregate.title( entity.getTitle() );
        notificationAggregate.body( entity.getBody() );
        if ( entity.getTone() != null ) {
            notificationAggregate.tone( Enum.valueOf( NotificationTone.class, entity.getTone() ) );
        }
        if ( entity.getType() != null ) {
            notificationAggregate.type( Enum.valueOf( NotificationType.class, entity.getType() ) );
        }
        notificationAggregate.dataJson( entity.getDataJson() );
        notificationAggregate.createdAt( entity.getCreatedAt() );
        notificationAggregate.readAt( entity.getReadAt() );

        return notificationAggregate.build();
    }

    private UUID domainRecipientUserUuid(NotificationAggregate notificationAggregate) {
        if ( notificationAggregate == null ) {
            return null;
        }
        Recipient recipient = notificationAggregate.getRecipient();
        if ( recipient == null ) {
            return null;
        }
        UUID userUuid = recipient.userUuid();
        if ( userUuid == null ) {
            return null;
        }
        return userUuid;
    }

    private String domainRecipientEmail(NotificationAggregate notificationAggregate) {
        if ( notificationAggregate == null ) {
            return null;
        }
        Recipient recipient = notificationAggregate.getRecipient();
        if ( recipient == null ) {
            return null;
        }
        String email = recipient.email();
        if ( email == null ) {
            return null;
        }
        return email;
    }

    private String domainRecipientPhoneNumber(NotificationAggregate notificationAggregate) {
        if ( notificationAggregate == null ) {
            return null;
        }
        Recipient recipient = notificationAggregate.getRecipient();
        if ( recipient == null ) {
            return null;
        }
        String phoneNumber = recipient.phoneNumber();
        if ( phoneNumber == null ) {
            return null;
        }
        return phoneNumber;
    }

    protected Recipient notificationJpaEntityToRecipient(NotificationJpaEntity notificationJpaEntity) {
        if ( notificationJpaEntity == null ) {
            return null;
        }

        UUID userUuid = null;
        String email = null;
        String phoneNumber = null;

        userUuid = notificationJpaEntity.getUserUuid();
        email = notificationJpaEntity.getEmail();
        phoneNumber = notificationJpaEntity.getPhoneNumber();

        Recipient recipient = new Recipient( userUuid, email, phoneNumber );

        return recipient;
    }
}

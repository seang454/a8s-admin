package co.istad.notification.dataaccess.adapter;

import co.istad.notification.dataaccess.entity.AlertChannelJpaEntity;
import co.istad.notification.dataaccess.repository.AlertChannelJpaRepository;
import co.istad.notification.service.dto.AlertChannel;
import co.istad.notification.service.port.output.AlertChannelRepositoryPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class AlertChannelRepositoryAdapter implements AlertChannelRepositoryPort {

    private final AlertChannelJpaRepository jpaRepository;

    @Override
    public List<AlertChannel> findAllByOwnerId(UUID ownerId) {
        return jpaRepository.findAllByOwnerIdOrderByCreatedAt(ownerId).stream().map(this::toDomain).toList();
    }

    @Override
    public Optional<AlertChannel> findByIdAndOwnerId(UUID id, UUID ownerId) {
        return jpaRepository.findByIdAndOwnerId(id, ownerId).map(this::toDomain);
    }

    @Override
    public AlertChannel save(AlertChannel channel) {
        return toDomain(jpaRepository.save(toEntity(channel)));
    }

    @Override
    public void deleteByIdAndOwnerId(UUID id, UUID ownerId) {
        jpaRepository.deleteByIdAndOwnerId(id, ownerId);
    }

    @Override
    public void recordSent(UUID id, Instant sentAt) {
        jpaRepository.recordSent(id, sentAt);
    }

    @Override
    public void recordFailure(UUID id, String error) {
        jpaRepository.recordFailure(id, error);
    }

    private AlertChannel toDomain(AlertChannelJpaEntity e) {
        return new AlertChannel(e.getId(), e.getOwnerId(), e.getType(), e.getName(), e.getDestination(),
                e.isEnabled(), e.isAlertOnDisconnect(), e.isAlertOnNodeUnhealthy(),
                e.isAlertOnPodCrash(), e.isAlertOnMetricThreshold(), e.isAlertOnLifecycle(), e.isSendResolved(),
                e.getCreatedAt(), e.getUpdatedAt(), e.getLastSentAt(), e.getLastError());
    }

    private AlertChannelJpaEntity toEntity(AlertChannel c) {
        return AlertChannelJpaEntity.builder()
                .id(c.id())
                .ownerId(c.ownerId())
                .type(c.type())
                .name(c.name())
                .destination(c.destination())
                .enabled(c.enabled())
                .alertOnDisconnect(c.alertOnDisconnect())
                .alertOnNodeUnhealthy(c.alertOnNodeUnhealthy())
                .alertOnPodCrash(c.alertOnPodCrash())
                .alertOnMetricThreshold(c.alertOnMetricThreshold())
                .alertOnLifecycle(c.alertOnLifecycle())
                .sendResolved(c.sendResolved())
                .createdAt(c.createdAt())
                .updatedAt(c.updatedAt())
                .lastSentAt(c.lastSentAt())
                .lastError(c.lastError())
                .build();
    }
}

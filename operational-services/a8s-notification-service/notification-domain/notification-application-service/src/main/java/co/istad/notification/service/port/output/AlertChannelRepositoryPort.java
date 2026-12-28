package co.istad.notification.service.port.output;

import co.istad.notification.service.dto.AlertChannel;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AlertChannelRepositoryPort {

    List<AlertChannel> findAllByOwnerId(UUID ownerId);

    Optional<AlertChannel> findByIdAndOwnerId(UUID id, UUID ownerId);

    AlertChannel save(AlertChannel channel);

    void deleteByIdAndOwnerId(UUID id, UUID ownerId);

    /** Only touches these two fields, so it cannot undo an edit or bring back a deleted channel. */
    void recordSent(UUID id, Instant sentAt);

    void recordFailure(UUID id, String error);
}

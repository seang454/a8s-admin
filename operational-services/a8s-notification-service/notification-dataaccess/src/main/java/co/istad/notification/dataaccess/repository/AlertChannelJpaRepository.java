package co.istad.notification.dataaccess.repository;

import co.istad.notification.dataaccess.entity.AlertChannelJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AlertChannelJpaRepository extends JpaRepository<AlertChannelJpaEntity, UUID> {

    List<AlertChannelJpaEntity> findAllByOwnerIdOrderByCreatedAt(UUID ownerId);

    Optional<AlertChannelJpaEntity> findByIdAndOwnerId(UUID id, UUID ownerId);

    @Transactional
    void deleteByIdAndOwnerId(UUID id, UUID ownerId);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("update AlertChannelJpaEntity c set c.lastSentAt = :sentAt, c.lastError = null where c.id = :id")
    void recordSent(@Param("id") UUID id, @Param("sentAt") Instant sentAt);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("update AlertChannelJpaEntity c set c.lastError = :error where c.id = :id")
    void recordFailure(@Param("id") UUID id, @Param("error") String error);
}

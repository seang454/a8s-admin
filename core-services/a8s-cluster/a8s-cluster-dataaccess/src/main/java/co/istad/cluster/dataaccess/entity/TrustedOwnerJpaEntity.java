package co.istad.cluster.dataaccess.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "trusted_metrics_owners")
@Getter
@NoArgsConstructor
@AllArgsConstructor
public class TrustedOwnerJpaEntity {

    @Id
    @Column(name = "owner_id", nullable = false, updatable = false)
    private UUID ownerId;

    @Column(name = "trusted_at", nullable = false)
    private Instant trustedAt;
}

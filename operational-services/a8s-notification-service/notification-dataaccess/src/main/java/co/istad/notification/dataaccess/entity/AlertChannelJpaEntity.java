package co.istad.notification.dataaccess.entity;

import co.istad.notification.service.dto.AlertChannel;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "alert_channels")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AlertChannelJpaEntity {

    @Id
    private UUID id;

    @Column(name = "owner_id", nullable = false)
    private UUID ownerId;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, length = 16, columnDefinition = "VARCHAR(16)")
    private AlertChannel.Type type;

    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "destination", nullable = false)
    private String destination;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "alert_on_disconnect", nullable = false)
    private boolean alertOnDisconnect;

    @Column(name = "alert_on_node_unhealthy", nullable = false)
    private boolean alertOnNodeUnhealthy;

    @Column(name = "alert_on_pod_crash", nullable = false)
    private boolean alertOnPodCrash;

    @Column(name = "alert_on_metric_threshold", nullable = false)
    private boolean alertOnMetricThreshold;

    @Column(name = "alert_on_lifecycle", nullable = false)
    private boolean alertOnLifecycle;

    @Column(name = "send_resolved", nullable = false)
    private boolean sendResolved;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "last_sent_at")
    private Instant lastSentAt;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;
}

package co.istad.cluster.dataaccess.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "clusters")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ClusterJpaEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "workspace_id", nullable = false)
    private UUID workspaceId;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "provider", nullable = false, length = 50)
    private String provider;

    @Column(name = "status", nullable = false, length = 50)
    private String status;

    @Column(name = "environment", nullable = false, length = 50)
    private String environment;

    @Column(name = "api_server_endpoint", length = 255)
    private String apiServerEndpoint;

    @Column(name = "kubeconfig_encrypted", columnDefinition = "TEXT")
    private String kubeconfigEncrypted;

    @Column(name = "default_ingress_domain", length = 255)
    private String defaultIngressDomain;

    @Column(name = "storage_provider", length = 50)
    private String storageProvider;

    @Column(name = "bridge_mode", length = 8)
    private String bridgeMode;

    @Column(name = "spoke_metrics_mode", length = 32)
    private String spokeMetricsMode;

    @Column(name = "metrics_host", length = 253)
    private String metricsHost;

    @Column(name = "metrics_port")
    private Integer metricsPort;

    @Column(name = "metrics_approved_address", length = 260)
    private String metricsApprovedAddress;

    @Column(name = "metrics_refused_address", length = 260)
    private String metricsRefusedAddress;

    @Column(name = "metrics_problem", length = 300)
    private String metricsProblem;

    @Column(name = "connection_mode", length = 30)
    private String connectionMode;

    @Column(name = "ownership_type", nullable = false, length = 20)
    private String ownershipType;

    @Column(name = "plan_tier_tag", length = 20)
    private String planTierTag;

    @Column(name = "agent_token", length = 128, unique = true)
    private String agentToken;

    @Column(name = "argocd_agent_status", length = 32)
    private String argocdAgentStatus;

    @Column(name = "argocd_agent_connected_at")
    private Instant argocdAgentConnectedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;
}

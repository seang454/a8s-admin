package co.istad.dbaas.dataaccess.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Entity
@Table(name = "gitops_database_deployments")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GitOpsDeploymentJpaEntity {

    /** kind/target cluster/namespace/release: one GitOps file per row. */
    @Id
    @Column(name = "id", nullable = false, updatable = false, length = 400)
    private String id;

    @Column(name = "kind", nullable = false, length = 20)
    private String kind;

    @Column(name = "deployment_id", length = 64)
    private String deploymentId;

    @Column(name = "target_cluster_name", nullable = false, length = 100)
    private String targetClusterName;

    @Column(name = "namespace", nullable = false, length = 100)
    private String namespace;

    @Column(name = "release_name", nullable = false, length = 100)
    private String releaseName;

    @Column(name = "details_json", nullable = false, columnDefinition = "TEXT")
    private String detailsJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
}

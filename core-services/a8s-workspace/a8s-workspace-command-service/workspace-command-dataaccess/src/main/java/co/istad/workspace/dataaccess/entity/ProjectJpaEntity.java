package co.istad.workspace.dataaccess.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "projects")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProjectJpaEntity {

    @Id
    private UUID id;

    @Column(name = "workspace_id", nullable = false)
    private UUID workspaceId;

    @Column(name = "user_uuid", nullable = false)
    private UUID userUuid;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(name = "architecture_type", length = 50)
    private String architectureType;

    @Column(name = "repo_url", length = 255)
    private String repoUrl;

    @Column(name = "repo_full_name", length = 255)
    private String repoFullName;

    @Column(name = "repo_provider", length = 50)
    private String repoProvider;

    @Column(length = 100)
    private String branch;

    @Column(length = 100)
    private String framework;

    @Column(name = "app_port")
    private Integer appPort;

    @Column(length = 50)
    private String status;

    @Column(name = "deploy_url", length = 255)
    private String deployUrl;

    @Column(name = "auto_deploy_enabled")
    private boolean autoDeployEnabled;

    @Column(name = "services_config_json", columnDefinition = "text")
    private String servicesConfigJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;
}

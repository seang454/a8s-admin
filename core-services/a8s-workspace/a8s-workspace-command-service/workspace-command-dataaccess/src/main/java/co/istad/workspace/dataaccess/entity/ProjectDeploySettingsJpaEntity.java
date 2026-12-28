package co.istad.workspace.dataaccess.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "project_deploy_settings")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class ProjectDeploySettingsJpaEntity {

    @Id
    @Column(name = "project_id")
    private UUID projectId;

    /** Encrypted as a whole: it holds the app's passwords. */
    @Column(name = "encrypted_settings", nullable = false, columnDefinition = "text")
    private String encryptedSettings;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}

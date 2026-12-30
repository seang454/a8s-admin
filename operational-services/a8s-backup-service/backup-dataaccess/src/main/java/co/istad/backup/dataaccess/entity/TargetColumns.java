package co.istad.backup.dataaccess.entity;

import co.istad.backup.domain.DatabaseTarget;
import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Embeddable
@Getter
@NoArgsConstructor
@AllArgsConstructor
public class TargetColumns {

    @Column(name = "workspace_id", nullable = false)
    private UUID workspaceId;
    @Column(name = "database_name", nullable = false)
    private String databaseName;
    @Column(name = "engine", nullable = false, length = 30)
    private String engine;
    @Column(name = "cluster_id", nullable = false)
    private UUID clusterId;
    @Column(name = "namespace", nullable = false)
    private String namespace;
    @Column(name = "pod", nullable = false)
    private String pod;
    @Column(name = "permit", nullable = false)
    private String permit;

    static TargetColumns of(DatabaseTarget target) {
        return new TargetColumns(target.workspaceId(), target.name(), target.engine(), target.clusterId(), target.namespace(),
                target.pod(), target.permit());
    }

    DatabaseTarget toTarget(UUID databaseId) {
        return new DatabaseTarget(databaseId, workspaceId, databaseName, engine, clusterId, namespace, pod, permit);
    }
}

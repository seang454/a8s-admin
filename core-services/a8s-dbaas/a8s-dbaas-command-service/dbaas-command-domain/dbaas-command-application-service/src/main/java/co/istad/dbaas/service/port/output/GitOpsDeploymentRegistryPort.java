package co.istad.dbaas.service.port.output;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Remembers which GitOps file belongs to which database. Without it, a database
 * could no longer be listed or deleted after this service restarts.
 */
public interface GitOpsDeploymentRegistryPort {

    enum Kind { SINGLE, CLUSTER }

    /**
     * @param deploymentId id of the database_deployments row, or null when the database has none
     * @param details      what the API returns for this database; must never hold credentials
     */
    record Entry(
            Kind kind,
            String deploymentId,
            String targetClusterName,
            String namespace,
            String releaseName,
            Map<String, Object> details
    ) {}

    void save(Entry entry);

    Optional<Entry> findByDeploymentId(String deploymentId);

    List<Entry> findAll(Kind kind, String namespace);

    /** Every database on one cluster, of all workspaces. */
    List<Entry> findAllOnCluster(String targetClusterName);

    void delete(Entry entry);
}

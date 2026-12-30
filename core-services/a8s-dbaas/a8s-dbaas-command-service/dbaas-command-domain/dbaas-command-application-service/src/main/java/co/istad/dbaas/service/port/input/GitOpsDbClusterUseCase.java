package co.istad.dbaas.service.port.input;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Input Port for deploying and managing HA Database Clusters via GitOps (db-cluster-gitops + argocd-agent).
 */
public interface GitOpsDbClusterUseCase {

    /** The ports of public databases that cannot share port 443. */
    record PublicPorts(int first, int last, int free) {}

    PublicPorts findPublicPorts(String targetClusterName);

    /** The cluster a cluster-database payload asks for, read the same way as when deploying it. */
    Optional<String> findTargetCluster(Map<String, Object> payload);

    /**
     * Where a database is on its cluster.
     *
     * @param clusterEngine null for a single database
     */
    record Placement(String targetClusterName, String namespace, String releaseName, String clusterEngine) {}

    /** Where this payload would put a new database; empty when a known one is there, which deploying it reports. */
    Optional<Placement> findPlacement(boolean cluster, String namespace, Map<String, Object> payload);

    Map<String, Object> deployClusterDatabase(String namespace, Map<String, Object> payload);

    Map<String, Object> deploySingleDatabase(String namespace, Map<String, Object> payload);

    /** What is known of a single database, without its password. Empty when it was not deployed with GitOps. */
    Optional<Map<String, Object>> findSingleDatabase(String deploymentId);

    /** Removes the GitOps file of a database_deployments row, whether it is a single database or a cluster. Tells its {@link Placement}. */
    Map<String, Object> deleteDatabaseDeployment(String deploymentId, String namespace, String releaseName, String engine, String targetClusterNameOverride);

    List<Map<String, Object>> listClusters(String namespace);

    Optional<Map<String, Object>> getCluster(String namespace, String clusterId);

    /** Empty when no such cluster is known in the namespace. */
    Optional<Map<String, Object>> deleteClusterDatabase(String namespace, String clusterId, String targetClusterNameOverride);
}

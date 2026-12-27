package co.istad.cluster.service.port.input;

import co.istad.cluster.service.dto.ClusterRemovalPlan;

import java.util.Set;
import java.util.UUID;

public interface DeleteClusterUseCase {

    /** Reads the cluster and says what removing it would delete. Changes nothing. */
    ClusterRemovalPlan planRemoval(UUID clusterId);

    /**
     * Removes everything A8S installed, then the A8S entry. Tools of unknown origin stay unless their key is
     * in {@code confirmedTools}.
     *
     * @throws co.istad.cluster.service.exception.ClusterRemovalBlockedException when it is not safe to start
     */
    void deleteCluster(UUID clusterId, Set<String> confirmedTools);

    /** Removes the A8S entry only. Nothing is deleted on the cluster itself. */
    void forgetCluster(UUID clusterId);
}

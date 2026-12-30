package co.istad.dbaas.application.service;

import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase.Placement;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Kubernetes keeps the disks of a deleted database and gives them to the next one of the same name. */
@Service
@RequiredArgsConstructor
@Slf4j
public class DatabaseDiskService {

    static final String LEFT_OVER = "The disks of an earlier database with this name are still on the cluster, and the new one would start "
            + "with its old data and password. Choose another name. If you deleted it just now, wait a minute and try again.";
    /** The agent of a cluster is back within seconds when its connection breaks. */
    private static final int ATTEMPTS = 3;

    private final DatabasePodClient cluster;
    long pauseMillis = 4_000;

    /** Why no database can be made there; empty also when the cluster gives no answer. */
    public Optional<String> findObstacle(Placement place, String authHeader) {
        List<?> found = cluster.disks(false, place.targetClusterName(), place.namespace(), place.releaseName(), place.clusterEngine(), authHeader);
        return found == null || found.isEmpty() ? Optional.empty() : Optional.of(LEFT_OVER);
    }

    /**
     * @param deleted what is known of the database that was just deleted
     * @return false when its disks are still there
     */
    public boolean delete(Map<String, Object> deleted, String authHeader) {
        if (!(deleted.get("placement") instanceof Placement place)) {
            return true; // it never got to a cluster
        }
        for (int attempt = 1; ; attempt++) {
            if (cluster.disks(true, place.targetClusterName(), place.namespace(), place.releaseName(), place.clusterEngine(), authHeader) != null) {
                return true;
            }
            if (attempt == ATTEMPTS) {
                log.warn("The disks of {}/{} are still on {}", place.namespace(), place.releaseName(), place.targetClusterName());
                return false;
            }
            try {
                Thread.sleep(pauseMillis);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}

package co.istad.dbaas.service.port.input;

import java.util.Map;

/**
 * Changes a database that already runs. The GitOps file stays the only source of its settings, so Argo CD never puts
 * an old one back. Every method throws NoSuchElementException when the database is not known.
 */
public interface ChangeDatabaseUseCase {

    /** @param clusterId null for a single database, which has a deploymentId instead */
    record Ref(String deploymentId, String namespace, String clusterId) {
        public static Ref single(String deploymentId) {
            return new Ref(deploymentId, null, null);
        }

        public static Ref cluster(String namespace, String clusterId) {
            return new Ref(null, namespace, clusterId);
        }
    }

    /** CPU and memory of each server of a cluster, as Kubernetes writes them. */
    record Size(String cpuRequest, String memoryRequest, String cpuLimit, String memoryLimit) {}

    /**
     * What is null stays as it is.
     *
     * @param profile       one of the offered sizes
     * @param size          for a cluster, what its profile means
     * @param servers       for a cluster
     * @param networkPolicy for a single database: only its own workspace can connect
     */
    record Change(String profile, Size size, Integer servers, Boolean networkPolicy, String version) {}

    /** Runs a script inside the database and throws when it fails. */
    @FunctionalInterface
    interface ScriptRunner {
        void run(Map<String, Object> database, String container, String script);
    }

    record NewPassword(String username, String password) {}

    /** @return what is known of the database now */
    Map<String, Object> change(Ref ref, Change change);

    /**
     * @param requested null for a random one
     * @param runner    only used for a single database; the operator of a cluster changes the password itself
     */
    NewPassword changePassword(Ref ref, String requested, ScriptRunner runner);

    /** For A8S itself, to work inside the database with the rights of its user. Never send it anywhere. */
    String currentPassword(Ref ref);

    /** Notes and switches that only A8S uses. */
    Map<String, Object> saveSettings(Ref ref, Map<String, Object> settings);
}

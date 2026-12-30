package co.istad.orchestrator.service.port.output;

/** The files that Argo CD runs the single-app projects from. */
public interface MonolithGitOpsPort {

    enum Result { REMOVED, ABSENT, NOT_CONFIGURED }

    /**
     * Takes an app out of Git, after which Argo CD removes it from the cluster.
     *
     * @throws RuntimeException when Git does not answer or refuses; nothing was changed then
     */
    Result remove(String workspaceId, String userId, String projectName);

    /** The name the app has in Argo CD, which is also on its pods as {@code app.kubernetes.io/instance}. */
    String appName(String userId, String projectName);
}

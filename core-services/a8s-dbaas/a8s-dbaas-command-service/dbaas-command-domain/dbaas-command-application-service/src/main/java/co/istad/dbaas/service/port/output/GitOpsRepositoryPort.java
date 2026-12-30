package co.istad.dbaas.service.port.output;

import java.util.List;
import java.util.Map;

/**
 * Output Port for committing and deleting GitOps manifests/values in the external Git repository.
 */
public interface GitOpsRepositoryPort {

    /**
     * Applies all changes in a single commit, so a database is never half created or half removed.
     *
     * @param changes path to new content, or to null when the file must be deleted
     * @return the commit, or null when every file to delete was already gone
     */
    String commitChanges(String repoUrl, Map<String, String> changes, String commitMessage);

    /** The content of a file in the repository's default revision. */
    String readFile(String repoUrl, String path);

    /** Paths of every file in the repository's default revision. */
    List<String> listFiles(String repoUrl);

    String getRepoUrl();

    String getSingleDbRepoUrl();

    String getDefaultRevision();

    String getBlueprintsRepoUrl();

    String getHaDbChartPath();

    String getSingleDbChartRoot();
}

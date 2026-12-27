package co.istad.dbaas.service.port.output;

import java.util.List;

/**
 * Output Port for committing and deleting GitOps manifests/values in the external Git repository.
 */
public interface GitOpsRepositoryPort {

    String commitFile(String filePath, String content, String commitMessage);

    default String commitFileToRepo(String repoUrl, String filePath, String content, String commitMessage) {
        return commitFile(filePath, content, commitMessage);
    }

    /** Succeeds when the file is already gone; throws when it could not be removed. */
    void deleteFile(String filePath, String commitMessage);

    default void deleteFileFromRepo(String repoUrl, String filePath, String commitMessage) {
        deleteFile(filePath, commitMessage);
    }

    /** Paths of every file in the repository's default revision. */
    List<String> listFiles(String repoUrl);

    String getRepoUrl();

    default String getSingleDbRepoUrl() {
        return getRepoUrl();
    }

    String getDefaultRevision();

    String getBlueprintsRepoUrl();

    String getHaDbChartPath();
}

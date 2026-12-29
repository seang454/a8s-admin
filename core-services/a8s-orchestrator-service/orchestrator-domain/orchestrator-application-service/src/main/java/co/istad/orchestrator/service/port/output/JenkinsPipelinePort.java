package co.istad.orchestrator.service.port.output;

import java.util.Optional;

public interface JenkinsPipelinePort {

    record MicroservicesBuildRequest(
            String userId,
            String workspaceId,
            String projectName,
            String platformDomain,
            String gitopsBranch,
            String targetCluster,
            String servicesJson,
            String changedServices,
            boolean enableSonarQubeScan,
            boolean uploadDefectDojo,
            boolean destroyMode
    ) {
        public MicroservicesBuildRequest(
                String userId,
                String workspaceId,
                String projectName,
                String platformDomain,
                String gitopsBranch,
                String targetCluster,
                String servicesJson,
                String changedServices,
                boolean enableSonarQubeScan,
                boolean uploadDefectDojo
        ) {
            this(userId, workspaceId, projectName, platformDomain, gitopsBranch, targetCluster,
                    servicesJson, changedServices, enableSonarQubeScan, uploadDefectDojo, false);
        }
    }

    record JenkinsTriggerResult(
            boolean triggered,
            String jobName,
            String queueUrl,
            Integer queueItemId,
            String message
    ) {}

    record JenkinsLogChunk(
            Integer buildNumber,
            String text,
            long nextOffset,
            boolean moreData,
            boolean queued,
            String result
    ) {}

    record MonolithBuildRequest(
            String userId,
            String workspaceId,
            String projectName,
            String repoUrl,
            String branch,
            String rootDirectory,
            int appPort,
            String platformDomain,
            String gitopsBranch,
            String targetCluster,
            String envJson,
            boolean enableSonarQubeScan,
            boolean enableTrivyScan,
            boolean uploadDefectDojo
    ) {}

    record MonolithDeleteRequest(
            String userId,
            String workspaceId,
            String projectName,
            String gitopsBranch,
            String targetCluster
    ) {}

    /** @param buildNumber the build whose image goes online again */
    record MonolithRollbackRequest(
            String userId,
            String workspaceId,
            String projectName,
            String gitopsBranch,
            String targetCluster,
            int buildNumber
    ) {}

    JenkinsTriggerResult triggerMicroservicesBuild(MicroservicesBuildRequest request);

    JenkinsTriggerResult triggerMonolithBuild(MonolithBuildRequest request);

    /** Removes a single-app project from GitOps and deletes its images from the registry. */
    JenkinsTriggerResult triggerMonolithDelete(MonolithDeleteRequest request);

    /** Puts the image of an earlier build online again, without building anything. */
    JenkinsTriggerResult triggerMonolithRollback(MonolithRollbackRequest request);

    JenkinsLogChunk fetchProgressiveLogs(String jobName, Integer queueItemId, Integer buildNumber, long startOffset);

    /**
     * The workspace a build was started for, or empty when there is no such build or it has none.
     *
     * @throws RuntimeException when Jenkins does not answer, which says nothing about the build
     */
    Optional<String> findBuildWorkspace(String jobName, int buildNumber);
}

package co.istad.orchestrator.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.application.service.ProjectCleanupMonitor;
import co.istad.orchestrator.application.service.ProjectRemovalService;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.domain.enums.PipelineStatus;
import co.istad.orchestrator.service.port.input.TriggerDeploymentPipelineUseCase;
import co.istad.orchestrator.service.port.output.DeploymentPipelineRepositoryPort;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@RestController
@RequiredArgsConstructor
@Slf4j
public class MicroservicePipelineController {

    /** One every two seconds: three hours, longer than Jenkins lets a build wait and run. */
    private static final int MAX_LOG_POLLS = 5400;
    private static final int MAX_LOG_CHARS = 2_000_000;
    /** The name becomes part of a Jenkins address, so it must not be able to change that address. */
    private static final Pattern JOB_NAME = Pattern.compile("[\\w-]+");

    private final TriggerDeploymentPipelineUseCase triggerDeploymentPipelineUseCase;
    private final DeploymentPipelineRepositoryPort pipelineRepositoryPort;
    private final ProjectCleanupMonitor projectCleanupMonitor;
    private final ProjectRemovalService projectRemovals;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;

    @Autowired(required = false)
    private JenkinsPipelinePort jenkinsPipelinePort;

    @Value("${workspace.service-url:http://localhost:20261}")
    private String workspaceServiceUrl;

    @Value("${a8s.internal-webhook-key:a8s-internal-webhook-dispatch-key}")
    private String internalWebhookKey;

    @Value("${a8s.git.allowed-hosts:github.com,gitlab.com}")
    private List<String> allowedGitHosts = List.of("github.com", "gitlab.com");

    @Value("${a8s.public-base-url:http://localhost:9999}")
    private String publicBaseUrl = "http://localhost:9999";

    // The default client of RestTemplate cannot send PATCH, which reports the end of a build to the project
    private final RestTemplate restTemplate = new RestTemplate(new org.springframework.http.client.JdkClientHttpRequestFactory());

    private static final String MONOLITH_JOB = "monolith-deploy-pipeline";
    /** What is recorded for the platform's own cluster. */
    private static final UUID DEFAULT_CLUSTER = UUID.nameUUIDFromBytes("a8s-default-cluster".getBytes());

    public record MicroservicesDeployRequest(
            UUID projectId,
            UUID clusterId,
            String userId,
            String workspaceId,
            String projectName,
            String platformDomain,
            String gitopsBranch,
            String targetCluster,
            String servicesJson,
            String changedServices,
            Boolean enableSonarQubeScan,
            Boolean uploadDefectDojo
    ) {}

    public record MonolithDeployRequest(
            UUID projectId,
            UUID clusterId,
            String userId,
            String workspaceId,
            String projectName,
            String repoUrl,
            String branch,
            String rootDirectory,
            Integer appPort,
            String platformDomain,
            String gitopsBranch,
            String targetCluster,
            String envJson,
            Boolean enableSonarQubeScan,
            Boolean enableTrivyScan,
            Boolean uploadDefectDojo
    ) {}

    @PostMapping("/api/v1/pipelines/monolithic/deploy")
    public ResponseEntity<Map<String, Object>> deployMonolith(
            @RequestBody MonolithDeployRequest request,
            Authentication authentication
    ) {
        Optional<ResponseEntity<Map<String, Object>>> refusal =
                refuse(request.projectId(), request.workspaceId(), request.targetCluster(), request.clusterId(), authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        return startMonolithDeploy(request);
    }

    @PostMapping("/api/v1/pipelines/monolithic/webhook-deploy")
    public ResponseEntity<Map<String, Object>> webhookDeployMonolith(
            @RequestHeader(value = "X-A8S-Internal-Key", required = false) String providedKey,
            @RequestBody MonolithDeployRequest request
    ) {
        return isInternalKey(providedKey) ? startMonolithDeploy(request) : refuseInternalKey();
    }

    /** Git pushes carry no user; this key stands in for the check. The gateway lets nobody else reach these addresses. */
    private boolean isInternalKey(String providedKey) {
        return providedKey != null && java.security.MessageDigest.isEqual(
                providedKey.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                internalWebhookKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static ResponseEntity<Map<String, Object>> refuseInternalKey() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "Invalid internal webhook key."));
    }

    private ResponseEntity<Map<String, Object>> startMonolithDeploy(MonolithDeployRequest request) {
        if (!isAllowedSource(request.repoUrl())) {
            return ResponseEntity.badRequest().body(Map.of(
                    "message", "Only repositories on " + String.join(" and ", allowedGitHosts) + " can be deployed."));
        }

        projectRemovals.deployed(request.workspaceId(), request.userId(), request.projectName());
        UUID resolvedProjectId = request.projectId() != null ? request.projectId() : UUID.randomUUID();
        UUID resolvedClusterId = request.clusterId();
        if (resolvedClusterId == null) {
            resolvedClusterId = UUID.nameUUIDFromBytes("a8s-default-cluster".getBytes());
        }
        String resolvedTargetCluster = (request.targetCluster() != null && !request.targetCluster().isBlank())
                ? request.targetCluster().trim()
                : (request.clusterId() != null ? "cluster-" + request.clusterId() : "");

        String effectivePlatformDomain = (request.platformDomain() != null && !request.platformDomain().isBlank())
                ? request.platformDomain().trim()
                : "seang.shop";
        if (resolvedTargetCluster.startsWith("cluster-")
                && !effectivePlatformDomain.toLowerCase(java.util.Locale.ROOT).startsWith("c-")) {
            String rawClusterId = resolvedTargetCluster.substring("cluster-".length()).replace("-", "");
            if (rawClusterId.length() >= 8) {
                effectivePlatformDomain = "c-" + rawClusterId.substring(0, 8) + "." + effectivePlatformDomain;
            }
        }

        DeploymentPipelineAggregate pipeline = triggerDeploymentPipelineUseCase.triggerPipeline(
                new TriggerDeploymentPipelineUseCase.TriggerPipelineCommand(
                        resolvedProjectId,
                        resolvedClusterId,
                        "monolith-deploy-pipeline:" + (request.projectName() != null ? request.projectName() : "app"),
                        request.branch() != null && !request.branch().isBlank() ? request.branch() : "main"
                )
        );

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("pipelineId", pipeline.getId());
        response.put("projectId", pipeline.getProjectId());
        response.put("targetCluster", resolvedTargetCluster);
        response.put("platformDomain", effectivePlatformDomain);
        response.put("status", pipeline.getStatus().name());

        if (jenkinsPipelinePort == null) {
            response.put("triggered", false);
            response.put("jenkinsJobName", "monolith-deploy-pipeline");
            response.put("message", "Jenkins adapter bean is not configured.");
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
        }

        JenkinsPipelinePort.JenkinsTriggerResult result;
        try {
            result = jenkinsPipelinePort.triggerMonolithBuild(
                    new JenkinsPipelinePort.MonolithBuildRequest(
                            request.userId(),
                            request.workspaceId(),
                            request.projectName(),
                            request.repoUrl(),
                            request.branch(),
                            request.rootDirectory(),
                            request.appPort() != null ? request.appPort() : 3000,
                            effectivePlatformDomain,
                            request.gitopsBranch() != null && !request.gitopsBranch().isBlank() ? request.gitopsBranch() : "main",
                            resolvedTargetCluster,
                            request.envJson(),
                            request.enableSonarQubeScan() == null || Boolean.TRUE.equals(request.enableSonarQubeScan()),
                            request.enableTrivyScan() == null || Boolean.TRUE.equals(request.enableTrivyScan()),
                            request.uploadDefectDojo() == null || Boolean.TRUE.equals(request.uploadDefectDojo())
                    )
            );
        } catch (Exception ex) {
            pipeline.setStatus(PipelineStatus.FAILED);
            pipeline.setErrorMessage(ex.getMessage());
            pipelineRepositoryPort.save(pipeline);
            throw ex;
        }

        pipeline.setJenkinsJobName(result.jobName());
        pipeline.setQueueItemId(result.queueItemId());
        pipeline.setStatus(result.triggered() ? PipelineStatus.RUNNING : PipelineStatus.FAILED);
        if (!result.triggered()) {
            pipeline.setErrorMessage(result.message());
        }
        pipelineRepositoryPort.save(pipeline);

        response.put("triggered", result.triggered());
        response.put("jenkinsJobName", result.jobName());
        response.put("queueUrl", result.queueUrl());
        response.put("queueItemId", result.queueItemId());
        response.put("status", pipeline.getStatus().name());
        response.put("message", result.message());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    @PostMapping("/api/v1/pipelines/microservices/webhook-deploy")
    public ResponseEntity<Map<String, Object>> webhookDeployMicroservices(
            @RequestHeader(value = "X-A8S-Internal-Key", required = false) String providedKey,
            @RequestBody MicroservicesDeployRequest request
    ) {
        return isInternalKey(providedKey) ? startMicroservicesDeploy(request) : refuseInternalKey();
    }

    @PostMapping("/api/v1/pipelines/microservices/destroy")
    public ResponseEntity<Map<String, Object>> destroyMicroservices(
            @RequestBody MicroservicesDeployRequest request,
            Authentication authentication
    ) {
        Optional<ResponseEntity<Map<String, Object>>> refusal =
                refuse(request.projectId(), request.workspaceId(), request.targetCluster(), request.clusterId(), authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }

        String resolvedTargetCluster = resolveDeployedCluster(request.targetCluster(), request.clusterId(), request.projectId());

        String servicesJson = (request.servicesJson() != null && !request.servicesJson().isBlank() && !"[]".equals(request.servicesJson().trim()))
                ? request.servicesJson()
                : "[{\"name\":\"teardown\"}]";

        projectRemovals.removeMicroservices(request.projectId(), request.workspaceId(), request.projectName(), resolvedTargetCluster);
        ResponseEntity<Map<String, Object>> cleanup = startCleanup(request.projectId(), request.userId(), request.projectName(), resolvedTargetCluster,
                () -> jenkinsPipelinePort.triggerMicroservicesBuild(
                        new JenkinsPipelinePort.MicroservicesBuildRequest(
                                request.userId(),
                                request.workspaceId(),
                                request.projectName(),
                                request.platformDomain() != null && !request.platformDomain().isBlank() ? request.platformDomain() : "seang.shop",
                                request.gitopsBranch() != null && !request.gitopsBranch().isBlank() ? request.gitopsBranch() : "master",
                                resolvedTargetCluster,
                                servicesJson,
                                "",
                                false,
                                false,
                                true
                        )
                ));
        if (!isTriggered(cleanup)) {
            projectRemovals.forget(request.projectId());
        }
        return cleanup;
    }

    @PostMapping("/api/v1/pipelines/monolithic/destroy")
    public ResponseEntity<Map<String, Object>> destroyMonolith(
            @RequestBody MonolithDeployRequest request,
            Authentication authentication
    ) {
        Optional<ResponseEntity<Map<String, Object>>> refusal =
                refuse(request.projectId(), request.workspaceId(), request.targetCluster(), request.clusterId(), authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }

        String resolvedTargetCluster = resolveDeployedCluster(request.targetCluster(), request.clusterId(), request.projectId());
        // At once, because Jenkins may be busy for a long time. It still runs: for the images, and for an app that
        // could not be removed here or that a running build brings back.
        boolean outOfGit = projectRemovals.removeMonolith(
                request.projectId(), request.userId(), request.workspaceId(), request.projectName(), resolvedTargetCluster);
        ResponseEntity<Map<String, Object>> cleanup = startCleanup(request.projectId(), request.userId(), request.projectName(), resolvedTargetCluster,
                () -> jenkinsPipelinePort.triggerMonolithDelete(
                        new JenkinsPipelinePort.MonolithDeleteRequest(
                                request.userId(),
                                request.workspaceId(),
                                request.projectName(),
                                request.gitopsBranch(),
                                resolvedTargetCluster
                        )
                ));
        if (isTriggered(cleanup)) {
            return cleanup;
        }
        if (!outOfGit) {
            projectRemovals.forget(request.projectId());
            return cleanup;
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "triggered", true,
                "message", "The app is being removed. Its old images stay, because Jenkins could not be asked to delete them."));
    }

    private static boolean isTriggered(ResponseEntity<Map<String, Object>> cleanup) {
        return cleanup.getBody() != null && Boolean.TRUE.equals(cleanup.getBody().get("triggered"));
    }

    /** The deleted projects whose app is not gone yet. */
    @GetMapping("/api/v1/pipelines/removals")
    public List<ProjectRemovalService.View> getRemovals(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        return projectRemovals.list(authentication, authHeader);
    }

    /** @param pipelineId the earlier deployment to go back to */
    public record MonolithRollbackRequest(
            UUID projectId,
            UUID pipelineId,
            String userId,
            String workspaceId,
            String projectName
    ) {}

    /** Puts an earlier version online again. Its image still exists, so this takes seconds instead of a new build. */
    @PostMapping("/api/v1/pipelines/monolithic/rollback")
    public ResponseEntity<Map<String, Object>> rollbackMonolith(
            @RequestBody MonolithRollbackRequest request,
            Authentication authentication
    ) {
        if (request.projectId() != null && !workspaceOwnershipGuard.canAccessProject(request.projectId(), authentication)) {
            return noAccessToProject();
        }
        List<DeploymentPipelineAggregate> runs = request.projectId() == null
                ? List.of()
                : pipelineRepositoryPort.findAllByProjectIdOrderByCreatedAtDesc(request.projectId());
        DeploymentPipelineAggregate earlier = runs.stream()
                .filter(run -> run.getId().equals(request.pipelineId()))
                .findFirst().orElse(null);
        if (earlier == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "This version does not exist any more."));
        }
        Integer build = onlineBuild(earlier);
        if (earlier.getStatus() != PipelineStatus.SUCCESS || build == null || !MONOLITH_JOB.equals(earlier.getJenkinsJobName())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "Only a version that was deployed successfully can be put online again."));
        }
        // The app stays on the cluster where it is now, also when this version was once installed on another one
        UUID clusterId = runs.getFirst().getClusterId();
        String targetCluster = DEFAULT_CLUSTER.equals(clusterId) ? "" : "cluster-" + clusterId;
        Optional<ResponseEntity<Map<String, Object>>> refusal =
                refuse(null, request.workspaceId(), targetCluster, null, authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        if (runs.stream().filter(run -> run.getStatus() == PipelineStatus.SUCCESS).findFirst()
                .map(run -> build.equals(onlineBuild(run))).orElse(false)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", "This version is already online."));
        }
        if (jenkinsPipelinePort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", "Jenkins is not configured."));
        }

        JenkinsPipelinePort.JenkinsTriggerResult result;
        try {
            result = jenkinsPipelinePort.triggerMonolithRollback(new JenkinsPipelinePort.MonolithRollbackRequest(
                    request.userId(), request.workspaceId(), request.projectName(), "main", targetCluster, build));
        } catch (Exception ex) {
            log.error("Could not start the rollback of project '{}': {}", request.projectName(), ex.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "The rollback could not be started. Please try again in a few minutes."));
        }
        if (!result.triggered()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", result.message()));
        }

        DeploymentPipelineAggregate rollback = triggerDeploymentPipelineUseCase.triggerPipeline(
                new TriggerDeploymentPipelineUseCase.TriggerPipelineCommand(
                        request.projectId(), clusterId, earlier.getPipelineName(), earlier.getGitCommitHash()));
        rollback.setContainerImageTag(String.valueOf(build));
        rollback.setJenkinsJobName(result.jobName());
        rollback.setQueueItemId(result.queueItemId());
        rollback.setStatus(PipelineStatus.RUNNING);
        pipelineRepositoryPort.save(rollback);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("triggered", true);
        body.put("pipelineId", rollback.getId());
        body.put("projectId", request.projectId());
        body.put("rollbackTo", build);
        body.put("jenkinsJobName", result.jobName());
        body.put("queueItemId", result.queueItemId());
        body.put("status", rollback.getStatus().name());
        body.put("message", result.message());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
    }

    /** The build whose image a run put online: of a rollback this is an earlier build, because it makes no image itself. */
    private static Integer onlineBuild(DeploymentPipelineAggregate run) {
        Integer earlier = rollbackTo(run);
        return earlier != null ? earlier : run.getBuildNumber();
    }

    private static Integer rollbackTo(DeploymentPipelineAggregate run) {
        String tag = run.getContainerImageTag();
        return tag != null && tag.matches("\\d{1,9}") ? Integer.valueOf(tag) : null;
    }

    /** This API is reachable through the gateway, so it cannot rely on the workspace service's own checks. */
    private Optional<ResponseEntity<Map<String, Object>>> refuse(
            UUID projectId, String workspace, String targetCluster, UUID clusterId, Authentication authentication
    ) {
        // Without this, a deployment into the caller's own workspace could be recorded for somebody else's project
        if (projectId != null && !workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return Optional.of(noAccessToProject());
        }
        String requested = targetCluster != null && !targetCluster.isBlank()
                ? targetCluster
                : (clusterId != null ? clusterId.toString() : null);
        return workspaceOwnershipGuard.findDeploymentRefusal(workspace, requested, authentication)
                .map(reason -> ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", reason)));
    }

    private static ResponseEntity<Map<String, Object>> noAccessToProject() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "You do not have access to this project."));
    }

    /** Checked here as well, because this address can be called without going through the project service. */
    private boolean isAllowedSource(String source) {
        if (source == null) {
            return false;
        }
        if (source.startsWith("zip+")) {
            String links = "zip+" + publicBaseUrl.replaceAll("/+$", "") + "/api/v1/project-sources/";
            return source.startsWith(links) && source.substring(links.length()).matches("[A-Za-z0-9_-]+");
        }
        try {
            java.net.URI uri = new java.net.URI(source.trim());
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getPort() == -1
                    && allowedGitHosts.stream().anyMatch(host -> host.trim().equalsIgnoreCase(uri.getHost()));
        } catch (java.net.URISyntaxException ex) {
            return false;
        }
    }

    /** Falls back to the cluster of the project's most recent deployment. */
    private String resolveDeployedCluster(String targetCluster, UUID clusterId, UUID projectId) {
        if (targetCluster != null && !targetCluster.isBlank()) {
            return targetCluster.trim();
        }
        UUID resolved = clusterId;
        if (resolved == null && projectId != null) {
            resolved = pipelineRepositoryPort.findAllByProjectIdOrderByCreatedAtDesc(projectId)
                    .stream()
                    .map(DeploymentPipelineAggregate::getClusterId)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        }
        return resolved != null ? "cluster-" + resolved : "";
    }

    /**
     * 202 with triggered=false means there is no Jenkins to clean up with; 502 means there is,
     * but the cleanup could not be started, so the caller must not treat the project as removed.
     */
    private ResponseEntity<Map<String, Object>> startCleanup(
            UUID projectId,
            String ownerId,
            String projectName,
            String targetCluster,
            Supplier<JenkinsPipelinePort.JenkinsTriggerResult> trigger
    ) {
        if (jenkinsPipelinePort == null) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                    "triggered", false,
                    "message", "Jenkins adapter bean is not configured."
            ));
        }

        JenkinsPipelinePort.JenkinsTriggerResult result;
        try {
            result = trigger.get();
        } catch (Exception ex) {
            log.error("Could not start cleanup of project '{}' ({}): {}", projectName, projectId, ex.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of(
                    "triggered", false,
                    "message", "Could not start the cleanup in Jenkins."
            ));
        }
        if (result.triggered()) {
            projectCleanupMonitor.watch(jenkinsPipelinePort, result,
                    new ProjectCleanupMonitor.CleanupTarget(projectId, ownerId, projectName),
                    problem -> projectRemovals.cleanupEnded(projectId, problem));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("triggered", result.triggered());
        body.put("jenkinsJobName", result.jobName());
        body.put("queueItemId", result.queueItemId());
        body.put("targetCluster", targetCluster);
        body.put("message", result.message());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
    }

    @PostMapping("/api/v1/pipelines/microservices/deploy")
    public ResponseEntity<Map<String, Object>> deployMicroservices(
            @RequestBody MicroservicesDeployRequest request,
            Authentication authentication
    ) {
        Optional<ResponseEntity<Map<String, Object>>> refusal =
                refuse(request.projectId(), request.workspaceId(), request.targetCluster(), request.clusterId(), authentication);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        return startMicroservicesDeploy(request);
    }

    private ResponseEntity<Map<String, Object>> startMicroservicesDeploy(MicroservicesDeployRequest request) {
        UUID resolvedProjectId = request.projectId() != null ? request.projectId() : UUID.randomUUID();
        UUID resolvedClusterId = request.clusterId();
        if (resolvedClusterId == null) {
            resolvedClusterId = pipelineRepositoryPort.findAllByProjectIdOrderByCreatedAtDesc(resolvedProjectId)
                    .stream()
                    .map(DeploymentPipelineAggregate::getClusterId)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
        }
        if (resolvedClusterId == null) {
            resolvedClusterId = UUID.nameUUIDFromBytes("a8s-default-cluster".getBytes());
        }

        String resolvedTargetCluster = (request.targetCluster() != null && !request.targetCluster().isBlank())
                ? request.targetCluster().trim()
                : "cluster-" + resolvedClusterId;

        DeploymentPipelineAggregate pipeline = triggerDeploymentPipelineUseCase.triggerPipeline(
                new TriggerDeploymentPipelineUseCase.TriggerPipelineCommand(
                        resolvedProjectId,
                        resolvedClusterId,
                        "deploy-microservices:" + (request.projectName() != null ? request.projectName() : "stack"),
                        request.gitopsBranch() != null && !request.gitopsBranch().isBlank() ? request.gitopsBranch() : "master"
                )
        );

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("pipelineId", pipeline.getId());
        response.put("projectId", pipeline.getProjectId());
        response.put("targetCluster", resolvedTargetCluster);
        response.put("status", pipeline.getStatus().name());

        if (jenkinsPipelinePort == null) {
            response.put("triggered", false);
            response.put("jenkinsJobName", "deploy-microservices");
            response.put("message", "Jenkins adapter bean is not configured.");
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
        }

        String effectivePlatformDomain = (request.platformDomain() != null && !request.platformDomain().isBlank())
                ? request.platformDomain().trim()
                : "seang.shop";
        if (resolvedTargetCluster != null && resolvedTargetCluster.startsWith("cluster-")
                && !effectivePlatformDomain.toLowerCase(java.util.Locale.ROOT).startsWith("c-")) {
            String rawClusterId = resolvedTargetCluster.substring("cluster-".length()).replace("-", "");
            if (rawClusterId.length() >= 8) {
                effectivePlatformDomain = "c-" + rawClusterId.substring(0, 8) + "." + effectivePlatformDomain;
            }
        }

        JenkinsPipelinePort.JenkinsTriggerResult result;
        try {
            result = jenkinsPipelinePort.triggerMicroservicesBuild(
                    new JenkinsPipelinePort.MicroservicesBuildRequest(
                            request.userId(),
                            request.workspaceId(),
                            request.projectName(),
                            effectivePlatformDomain,
                            request.gitopsBranch(),
                            resolvedTargetCluster,
                            request.servicesJson(),
                            request.changedServices(),
                            Boolean.TRUE.equals(request.enableSonarQubeScan()),
                            request.uploadDefectDojo() == null || Boolean.TRUE.equals(request.uploadDefectDojo())
                    )
            );
        } catch (Exception ex) {
            pipeline.setStatus(PipelineStatus.FAILED);
            pipeline.setErrorMessage(ex.getMessage());
            pipelineRepositoryPort.save(pipeline);
            throw ex;
        }

        pipeline.setJenkinsJobName(result.jobName());
        pipeline.setQueueItemId(result.queueItemId());
        pipeline.setStatus(result.triggered() ? PipelineStatus.RUNNING : PipelineStatus.FAILED);
        if (!result.triggered()) {
            pipeline.setErrorMessage(result.message());
        }
        pipelineRepositoryPort.save(pipeline);

        response.put("triggered", result.triggered());
        response.put("jenkinsJobName", result.jobName());
        response.put("queueUrl", result.queueUrl());
        response.put("queueItemId", result.queueItemId());
        response.put("message", result.message());

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/api/v1/pipelines/project/{projectId}")
    public ResponseEntity<Map<String, Object>> getProjectDeployments(@PathVariable UUID projectId, Authentication authentication) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return noAccessToProject();
        }
        List<DeploymentPipelineAggregate> runs = pipelineRepositoryPort.findAllByProjectIdOrderByCreatedAtDesc(projectId);
        int refreshed = 0;
        java.time.Instant staleCutoff = java.time.Instant.now().minus(java.time.Duration.ofMinutes(15));
        for (DeploymentPipelineAggregate run : runs) {
            boolean isActive = run.getStatus() == PipelineStatus.RUNNING || run.getStatus() == PipelineStatus.PENDING;
            if (!isActive) {
                continue;
            }
            if (run.getBuildNumber() == null && run.getQueueItemId() == null) {
                java.time.Instant created = run.getCreatedAt() != null ? run.getCreatedAt() : run.getStartedAt();
                if (created != null && created.isBefore(staleCutoff)) {
                    run.setStatus(PipelineStatus.FAILED);
                    if (run.getErrorMessage() == null || run.getErrorMessage().isBlank()) {
                        run.setErrorMessage("Build did not report completion (recorded before live tracking was enabled).");
                    }
                    pipelineRepositoryPort.save(run);
                }
                continue;
            }
            if (jenkinsPipelinePort != null && refreshed < 5) {
                refreshed++;
                try {
                    String jobName = (run.getJenkinsJobName() != null && !run.getJenkinsJobName().isBlank())
                            ? run.getJenkinsJobName()
                            : "deploy-microservices";
                    JenkinsPipelinePort.JenkinsLogChunk probe = jenkinsPipelinePort.fetchProgressiveLogs(
                            jobName, run.getQueueItemId(), run.getBuildNumber(), 0L
                    );
                    boolean changed = false;
                    if (probe.buildNumber() != null && !probe.buildNumber().equals(run.getBuildNumber())) {
                        run.setBuildNumber(probe.buildNumber());
                        changed = true;
                    }
                    if (!probe.moreData() && !probe.queued() && probe.result() != null && !probe.result().isBlank()) {
                        PipelineStatus mapped = mapJenkinsResultToStatus(probe.result());
                        if (mapped != run.getStatus()) {
                            run.setStatus(mapped);
                            changed = true;
                        }
                    }
                    if (changed) {
                        pipelineRepositoryPort.save(run);
                    }
                } catch (Exception ex) {
                    log.debug("Could not refresh Jenkins status for pipeline {}: {}", run.getId(), ex.getMessage());
                }
            }
        }

        int total = runs.size();
        int success = 0;
        int failed = 0;
        int running = 0;
        List<Map<String, Object>> runItems = new ArrayList<>();
        for (DeploymentPipelineAggregate run : runs) {
            PipelineStatus st = run.getStatus() != null ? run.getStatus() : PipelineStatus.PENDING;
            if (st == PipelineStatus.SUCCESS) success++;
            else if (st == PipelineStatus.FAILED || st == PipelineStatus.CANCELED) failed++;
            else running++;

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("pipelineId", run.getId());
            item.put("projectId", run.getProjectId());
            item.put("clusterId", run.getClusterId());
            item.put("pipelineName", run.getPipelineName());
            item.put("jenkinsJobName", run.getJenkinsJobName() != null ? run.getJenkinsJobName() : "deploy-microservices");
            item.put("queueItemId", run.getQueueItemId());
            item.put("buildNumber", run.getBuildNumber());
            item.put("rollbackTo", rollbackTo(run));
            item.put("branch", run.getGitCommitHash());
            item.put("status", st.name());
            item.put("errorMessage", run.getErrorMessage());
            item.put("createdAt", run.getCreatedAt() != null ? run.getCreatedAt() : run.getStartedAt());
            item.put("updatedAt", run.getUpdatedAt());
            runItems.add(item);
        }

        Map<String, Object> summary = Map.of(
                "total", total,
                "success", success,
                "failed", failed,
                "running", running
        );
        return ResponseEntity.ok(Map.of(
                "projectId", projectId.toString(),
                "summary", summary,
                "runs", runItems
        ));
    }

    /** The log of a build that has ended, in one piece. The text is empty when Jenkins does not have it. */
    @GetMapping("/api/v1/pipelines/{pipelineId}/log")
    public ResponseEntity<Map<String, Object>> getBuildLog(@PathVariable UUID pipelineId, Authentication authentication) {
        DeploymentPipelineAggregate run = pipelineRepositoryPort.findById(pipelineId)
                .filter(found -> workspaceOwnershipGuard.canAccessProject(found.getProjectId(), authentication)).orElse(null);
        if (run == null) {
            return ResponseEntity.notFound().build();
        }
        String text = "";
        if (jenkinsPipelinePort != null && run.getBuildNumber() != null && run.getJenkinsJobName() != null) {
            JenkinsPipelinePort.JenkinsLogChunk log =
                    jenkinsPipelinePort.fetchProgressiveLogs(run.getJenkinsJobName(), null, run.getBuildNumber(), 0L);
            text = log.moreData() || log.text() == null ? "" : log.text();
        }
        // The reason of a failure is at the end
        return ResponseEntity.ok(Map.of("text", text.length() > MAX_LOG_CHARS ? text.substring(text.length() - MAX_LOG_CHARS) : text));
    }

    @GetMapping(value = "/api/v1/jenkins/logs/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamJenkinsLogs(
            @RequestParam(value = "job", required = false, defaultValue = "deploy-microservices") String job,
            @RequestParam(value = "queueItem", required = false) Integer queueItem,
            @RequestParam(value = "build", required = false) Integer build,
            @RequestParam(value = "projectId", required = false) UUID projectId,
            @RequestParam(value = "pipelineId", required = false) UUID pipelineId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        SseEmitter emitter = new SseEmitter(0L);
        Thread.ofVirtual().start(() -> {
            long offset = 0L;
            Integer currentBuild = build;
            boolean ownBuild = false;
            boolean buildNumberSaved = false;
            try {
                if (jenkinsPipelinePort == null) {
                    emitter.send(SseEmitter.event().name("error").data("Jenkins log streamer is not configured."));
                    emitter.complete();
                    return;
                }
                if (!JOB_NAME.matcher(job).matches()) {
                    refuseLog(emitter);
                    return;
                }

                for (int tick = 0; tick < MAX_LOG_POLLS; tick++) {
                    JenkinsPipelinePort.JenkinsLogChunk chunk = jenkinsPipelinePort.fetchProgressiveLogs(
                            job, queueItem, currentBuild, offset
                    );
                    if (chunk.buildNumber() != null) {
                        currentBuild = chunk.buildNumber();
                        // Anyone can type a build number, so nothing of a build is sent or saved before this.
                        if (!ownBuild) {
                            Optional<String> workspace;
                            try {
                                workspace = jenkinsPipelinePort.findBuildWorkspace(job, currentBuild);
                            } catch (Exception ex) {
                                log.warn("Could not ask Jenkins who {}/{} belongs to: {}", job, currentBuild, ex.getMessage());
                                emitter.send(SseEmitter.event().name("status").data(Map.of(
                                        "status", "WAITING", "message", "Waiting for Jenkins to answer...")));
                                Thread.sleep(2000L);
                                continue;
                            }
                            if (workspace.isEmpty() || !workspaceOwnershipGuard.canAccessNamespace(workspace.get(), authentication)) {
                                refuseLog(emitter);
                                return;
                            }
                            ownBuild = true;
                        }
                        if (!buildNumberSaved && currentBuild > 0) {
                            buildNumberSaved = true;
                            updatePipelineRunState(pipelineId, job, queueItem, currentBuild, null, authentication);
                        }
                    }
                    if (chunk.text() != null && !chunk.text().isEmpty()) {
                        emitter.send(SseEmitter.event()
                                .name("log")
                                .data(Map.of(
                                        "buildNumber", currentBuild != null ? currentBuild : 0,
                                        "text", chunk.text(),
                                        "offset", chunk.nextOffset()
                                )));
                    } else if (chunk.queued() && tick % 5 == 0) {
                        emitter.send(SseEmitter.event()
                                .name("status")
                                .data(Map.of(
                                        "status", "QUEUED",
                                        "message", chunk.result() != null ? chunk.result() : "Queued in Jenkins..."
                                )));
                    } else if (tick % 5 == 0) {
                        emitter.send(SseEmitter.event()
                                .name("heartbeat")
                                .data(Map.of(
                                        "buildNumber", currentBuild != null ? currentBuild : 0,
                                        "status", "RUNNING"
                                )));
                    }
                    offset = chunk.nextOffset();

                    if (!chunk.moreData() && !chunk.queued() && chunk.result() != null) {
                        String finalResult = chunk.result();
                        updatePipelineRunState(pipelineId, job, queueItem, currentBuild, mapJenkinsResultToStatus(finalResult), authentication);
                        if (projectId != null && !isReplaced(projectId, job, currentBuild)) {
                            syncProjectStatusToWorkspace(
                                    projectId,
                                    "SUCCESS".equalsIgnoreCase(finalResult) ? "DEPLOYED" : "FAILED",
                                    authHeader
                            );
                        }
                        emitter.send(SseEmitter.event()
                                .name("complete")
                                .data(Map.of(
                                        "buildNumber", currentBuild != null ? currentBuild : 0,
                                        "result", finalResult
                                )));
                        emitter.complete();
                        return;
                    }
                    Thread.sleep(2000L);
                }
                emitter.complete();
            } catch (Exception ex) {
                log.debug("Jenkins SSE log stream closed for job '{}': {}", job, ex.getMessage());
                try {
                    emitter.completeWithError(ex);
                } catch (Exception ignored) {
                    // already closed
                }
            }
        });
        return emitter;
    }

    /** Whether the project has a newer build than this one, so that this one says nothing about it any more. */
    private boolean isReplaced(UUID projectId, String job, Integer build) {
        List<DeploymentPipelineAggregate> runs = pipelineRepositoryPort.findAllByProjectIdOrderByCreatedAtDesc(projectId);
        for (int i = 0; i < runs.size(); i++) {
            if (build != null && build.equals(runs.get(i).getBuildNumber()) && job.equals(runs.get(i).getJenkinsJobName())) {
                return i > 0;
            }
        }
        return false;
    }

    private static void refuseLog(SseEmitter emitter) throws IOException {
        emitter.send(SseEmitter.event().name("error").data(Map.of(
                "message", "This build is not in one of your workspaces, or Jenkins no longer has it.")));
        emitter.complete();
    }

    @PostMapping("/api/v1/pipelines/callback")
    public ResponseEntity<Map<String, Object>> handlePipelineCallback(
            @RequestBody Map<String, Object> payload,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader
    ) {
        if (payload == null || payload.get("projectId") == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "projectId is required."));
        }
        try {
            UUID projectId = UUID.fromString(String.valueOf(payload.get("projectId")).trim());
            String result = payload.get("result") != null ? String.valueOf(payload.get("result")).trim() : "FAILED";
            String mappedStatus = "SUCCESS".equalsIgnoreCase(result) ? "DEPLOYED" : "FAILED";
            syncProjectStatusToWorkspace(projectId, mappedStatus, authHeader);
            return ResponseEntity.ok(Map.of("projectId", projectId.toString(), "status", mappedStatus));
        } catch (Exception ex) {
            return ResponseEntity.badRequest().body(Map.of("message", "Invalid callback payload: " + ex.getMessage()));
        }
    }

    private void syncProjectStatusToWorkspace(UUID projectId, String status, String authHeader) {
        try {
            String url = workspaceServiceUrl.replaceAll("/+$", "") + "/api/v1/projects/" + projectId + "/status";
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            if (authHeader != null && !authHeader.isBlank()) {
                headers.set(HttpHeaders.AUTHORIZATION, authHeader);
            }
            restTemplate.exchange(
                    url,
                    HttpMethod.PATCH,
                    new HttpEntity<>(Map.of("status", status), headers),
                    Map.class
            );
            log.info("Saga async status sync: updated project {} -> {}", projectId, status);
        } catch (Exception ex) {
            log.warn("Saga async status sync failed for project {} -> {}: {}", projectId, status, ex.getMessage());
        }
    }

    @DeleteMapping("/api/v1/pipelines/{pipelineId}")
    public ResponseEntity<Void> deletePipelineRun(@PathVariable UUID pipelineId, Authentication authentication) {
        // The same answer for somebody else's run as for none, so nobody can find out which ones exist
        if (pipelineRepositoryPort.findById(pipelineId)
                .filter(run -> workspaceOwnershipGuard.canAccessProject(run.getProjectId(), authentication)).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        pipelineRepositoryPort.deleteById(pipelineId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/api/v1/pipelines/project/{projectId}/failed")
    public ResponseEntity<Map<String, Object>> clearFailedPipelineRuns(@PathVariable UUID projectId, Authentication authentication) {
        if (!workspaceOwnershipGuard.canAccessProject(projectId, authentication)) {
            return noAccessToProject();
        }
        List<DeploymentPipelineAggregate> runs = pipelineRepositoryPort.findAllByProjectIdOrderByCreatedAtDesc(projectId);
        int deleted = 0;
        for (DeploymentPipelineAggregate run : runs) {
            if (run.getStatus() == PipelineStatus.FAILED || run.getStatus() == PipelineStatus.CANCELED) {
                pipelineRepositoryPort.deleteById(run.getId());
                deleted++;
            }
        }
        return ResponseEntity.ok(Map.of("deleted", deleted));
    }

    private void updatePipelineRunState(
            UUID pipelineId,
            String jobName,
            Integer queueItemId,
            Integer buildNumber,
            PipelineStatus terminalStatus,
            Authentication authentication
    ) {
        try {
            Optional<DeploymentPipelineAggregate> opt = Optional.empty();
            if (pipelineId != null) {
                opt = pipelineRepositoryPort.findById(pipelineId);
            }
            if (opt.isEmpty() && queueItemId != null) {
                opt = pipelineRepositoryPort.findByJobAndQueueItemId(
                        jobName != null ? jobName : "deploy-microservices",
                        queueItemId
                );
            }
            // The caller names the run, so owning the build whose log is shown says nothing about it
            if (opt.isEmpty() || !workspaceOwnershipGuard.canAccessProject(opt.get().getProjectId(), authentication)) {
                return;
            }
            DeploymentPipelineAggregate run = opt.get();
            if (buildNumber != null && buildNumber > 0) {
                run.setBuildNumber(buildNumber);
            }
            if (terminalStatus != null) {
                run.setStatus(terminalStatus);
            }
            pipelineRepositoryPort.save(run);
        } catch (Exception ex) {
            log.debug("Could not persist pipeline run state: {}", ex.getMessage());
        }
    }

    private static PipelineStatus mapJenkinsResultToStatus(String result) {
        if (result == null) {
            return PipelineStatus.RUNNING;
        }
        return switch (result.trim().toUpperCase()) {
            case "SUCCESS" -> PipelineStatus.SUCCESS;
            case "ABORTED" -> PipelineStatus.CANCELED;
            case "FAILURE", "FAILED", "UNSTABLE", "ERROR" -> PipelineStatus.FAILED;
            default -> PipelineStatus.RUNNING;
        };
    }
}

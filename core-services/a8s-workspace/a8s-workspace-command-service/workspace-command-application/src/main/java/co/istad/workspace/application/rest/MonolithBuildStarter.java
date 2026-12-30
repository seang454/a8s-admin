package co.istad.workspace.application.rest;

import co.istad.workspace.application.service.ProjectDeploySettings;
import co.istad.workspace.application.service.ProjectSourceArchives;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.UpdateProjectStatusUseCase;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Starts the build of a single-app project, the first one as well as every later one. */
@Component
@RequiredArgsConstructor
@Slf4j
class MonolithBuildStarter {

    private final UpdateProjectStatusUseCase updateProjectStatusUseCase;
    private final ObjectMapper objectMapper;
    private final ProjectSourceArchives archives;
    private final RestTemplate restTemplate = new RestTemplate();

    @Value("${a8s.orchestrator.base-url:http://localhost:20266}")
    private String orchestratorServiceUrl;

    @Value("${a8s.platform.default-domain:seang.shop}")
    private String defaultPlatformDomain;

    static boolean isLive(ProjectAggregate project) {
        return "DEPLOYED".equalsIgnoreCase(project.getStatus()) || "RUNNING".equalsIgnoreCase(project.getStatus());
    }

    static String namespaceOf(WorkspaceAggregate workspace) {
        return StringUtils.hasText(workspace.getNamespace()) ? workspace.getNamespace().trim() : workspace.getId().toString();
    }

    ResponseEntity<Map<String, Object>> start(
            ProjectAggregate project, WorkspaceAggregate workspace, ProjectDeploySettings settings, String authHeader
    ) {
        return start(project, workspace, settings, project.getBranch(), "deploy", HttpHeaders.AUTHORIZATION, authHeader);
    }

    /** @param ref the branch that was pushed, or a tag as refs/tags/... */
    ResponseEntity<Map<String, Object>> startAfterPush(
            ProjectAggregate project, WorkspaceAggregate workspace, ProjectDeploySettings settings, String ref, String internalKey
    ) {
        return start(project, workspace, settings, ref, "webhook-deploy", "X-A8S-Internal-Key", internalKey);
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map<String, Object>> start(
            ProjectAggregate project, WorkspaceAggregate workspace, ProjectDeploySettings settings, String ref,
            String action, String loginHeader, String login
    ) {
        String projectName = project.getName();
        String targetClusterId = settings.targetClusterId() != null ? settings.targetClusterId().trim() : "";
        UUID parsedClusterId = parseUuid(targetClusterId);
        String targetCluster = parsedClusterId != null ? "cluster-" + parsedClusterId : targetClusterId;

        String effectiveDomain = StringUtils.hasText(settings.platformDomain())
                ? settings.platformDomain().trim()
                : defaultPlatformDomain;
        if (targetCluster.startsWith("cluster-")
                && !effectiveDomain.toLowerCase(Locale.ROOT).startsWith("c-")) {
            String rawClusterId = targetCluster.substring("cluster-".length()).replace("-", "");
            if (rawClusterId.length() >= 8) {
                effectiveDomain = "c-" + rawClusterId.substring(0, 8) + "." + effectiveDomain;
            }
        }
        String workspaceNs = namespaceOf(workspace);
        String hostLabel = (projectName + "-" + workspaceNs)
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("^-+|-+$", "")
                .replaceAll("-{2,}", "-");
        if (hostLabel.length() > 63) {
            hostLabel = hostLabel.substring(0, 63).replaceAll("-+$", "");
        }
        String expectedDeployUrl = "https://" + hostLabel + "." + effectiveDomain;
        // A running app stays live while its next version is built, and also when that build fails.
        boolean live = isLive(project);
        if (!live) {
            try {
                updateProjectStatusUseCase.updateProjectStatus(project.getId(), "DEPLOYING", expectedDeployUrl);
            } catch (Exception ex) {
                log.debug("Could not pre-save deployUrl for monolith project {}: {}", project.getId(), ex.getMessage());
            }
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", project.getId().toString());
        response.put("projectId", project.getId().toString());
        response.put("name", projectName);
        response.put("projectName", projectName);
        response.put("workspaceId", workspace.getId().toString());
        response.put("workspaceNamespace", workspaceNs);
        response.put("targetCluster", targetCluster);
        response.put("deployUrl", expectedDeployUrl);
        response.put("jenkinsJobName", "monolith-deploy-pipeline");

        try {
            Map<String, Object> orchestratorBody = new LinkedHashMap<>();
            orchestratorBody.put("projectId", project.getId());
            orchestratorBody.put("clusterId", parsedClusterId);
            orchestratorBody.put("userId", project.getUserUuid().toString());
            orchestratorBody.put("workspaceId", workspaceNs);
            orchestratorBody.put("projectName", projectName);
            // "zip+" tells the pipeline to download a file instead of cloning a repository
            orchestratorBody.put("repoUrl", StringUtils.hasText(project.getRepoUrl())
                    ? project.getRepoUrl()
                    : "zip+" + archives.createDownloadUrl(project.getId()).orElseThrow(
                            () -> new IllegalStateException("The ZIP file of this project is missing.")));
            orchestratorBody.put("branch", ref);
            orchestratorBody.put("rootDirectory", StringUtils.hasText(settings.rootDirectory()) ? settings.rootDirectory().trim() : ".");
            orchestratorBody.put("appPort", project.getAppPort());
            orchestratorBody.put("platformDomain", effectiveDomain);
            orchestratorBody.put("gitopsBranch", "main");
            orchestratorBody.put("targetCluster", targetCluster);
            orchestratorBody.put("envJson", objectMapper.writeValueAsString(settings.envVars()));
            orchestratorBody.put("enableSonarQubeScan", !Boolean.FALSE.equals(settings.enableSonarQubeScan()));
            orchestratorBody.put("enableTrivyScan", !Boolean.FALSE.equals(settings.enableTrivyScan()));
            orchestratorBody.put("uploadDefectDojo", !Boolean.FALSE.equals(settings.uploadDefectDojo()));

            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            if (StringUtils.hasText(login)) {
                headers.set(loginHeader, login);
            }
            String url = orchestratorServiceUrl.replaceAll("/+$", "") + "/api/v1/pipelines/monolithic/" + action;
            ResponseEntity<Map> orchResp = restTemplate.exchange(
                    url, HttpMethod.POST, new HttpEntity<>(orchestratorBody, headers), Map.class);
            if (orchResp.getBody() != null) {
                response.putAll(orchResp.getBody());
            }
            if (Boolean.FALSE.equals(response.get("triggered")) && !live) {
                markFailed(project.getId());
            }
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
        } catch (Exception ex) {
            log.error("Failed to dispatch monolith deploy for project '{}': {}", projectName, ex.getMessage());
            if (!live) {
                markFailed(project.getId());
            }
            response.put("triggered", false);
            response.put("status", "FAILED");
            response.put("message", "The deployment could not be started, so nothing was installed. "
                    + "The build server may be unavailable. Please try again in a few minutes.");
            // Not 502: Cloudflare replaces that answer with its own page, and the message would be lost.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(response);
        }
    }

    /** No build will ever report back, so without this the project would stay "deploying" for good. */
    private void markFailed(UUID projectId) {
        try {
            updateProjectStatusUseCase.updateProjectStatus(projectId, "FAILED", null);
        } catch (Exception ex) {
            log.warn("Could not mark project {} as failed: {}", projectId, ex.getMessage());
        }
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}

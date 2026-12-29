package co.istad.orchestrator.infrastructure.cicd.adapter;

import co.istad.orchestrator.infrastructure.cicd.config.JenkinsProperties;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import javax.net.ssl.*;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Slf4j
public class JenkinsClientAdapter implements JenkinsPipelinePort {

    private static final int MAX_PARENT_BUILDS = 4;
    private static final Pattern QUEUE_ITEM_PATTERN = Pattern.compile("/queue/item/(\\d+)");

    private final JenkinsProperties properties;
    private final RestTemplate restTemplate;

    public JenkinsClientAdapter(JenkinsProperties properties) {
        this.properties = properties;
        this.restTemplate = createRestTemplate(properties.isBypassSslVerification());
    }

    @Override
    public JenkinsTriggerResult triggerMicroservicesBuild(MicroservicesBuildRequest request) {
        String jobName = StringUtils.hasText(properties.getMicroserviceJobName())
                ? properties.getMicroserviceJobName().trim()
                : "deploy-microservices";

        if (!properties.isEnabled()) {
            log.info("Jenkins integration is disabled; skipping trigger for job '{}'", jobName);
            return new JenkinsTriggerResult(false, jobName, null, null, "Jenkins integration is disabled.");
        }
        if (!StringUtils.hasText(properties.getBaseUrl()) || !StringUtils.hasText(properties.getApiToken())) {
            log.warn("Jenkins base-url or api-token is not configured; cannot trigger '{}'", jobName);
            return new JenkinsTriggerResult(
                    false,
                    jobName,
                    null,
                    null,
                    "Jenkins URL or API token is not configured (set JENKINS_URL, JENKINS_USERNAME, JENKINS_API_TOKEN)."
            );
        }

        String baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        String triggerUrl = baseUrl + "/job/" + jobName + "/buildWithParameters";

        HttpHeaders headers = buildAuthHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        applyCsrfCrumbIfAvailable(baseUrl, headers);

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("USER_ID", safe(request.userId()));
        form.add("WORKSPACE_ID", safe(request.workspaceId()));
        form.add("PROJECT_NAME", StringUtils.hasText(request.projectName()) ? request.projectName().trim() : "workspace-stack");
        form.add("PLATFORM_DOMAIN", StringUtils.hasText(request.platformDomain())
                ? request.platformDomain().trim()
                : properties.getDefaultPlatformDomain());
        form.add("GITOPS_BRANCH", StringUtils.hasText(request.gitopsBranch())
                ? request.gitopsBranch().trim()
                : properties.getGitopsBranch());
        form.add("TARGET_CLUSTER", safe(request.targetCluster()));
        form.add("SERVICES_JSON", StringUtils.hasText(request.servicesJson()) ? request.servicesJson() : "[]");
        form.add("CHANGED_SERVICES", safe(request.changedServices()));
        form.add("ENABLE_SONARQUBE_SCAN", String.valueOf(request.enableSonarQubeScan()));
        form.add("UPLOAD_DEFECTDOJO", String.valueOf(request.uploadDefectDojo()));
        form.add("ENABLE_GITOPS_UPDATE", "true");
        form.add("DESTROY_MODE", String.valueOf(request.destroyMode()));

        try {
            log.info("Triggering Jenkins job '{}' at {} (project='{}', targetCluster='{}')",
                    jobName, triggerUrl, request.projectName(), request.targetCluster());
            ResponseEntity<String> response = restTemplate.exchange(
                    triggerUrl,
                    HttpMethod.POST,
                    new HttpEntity<>(form, headers),
                    String.class
            );

            URI location = response.getHeaders().getLocation();
            String queueUrl = location != null ? location.toString() : null;
            Integer queueItemId = extractQueueItemId(queueUrl);

            log.info("Jenkins job '{}' triggered: HTTP {}, queueUrl={}, queueItemId={}",
                    jobName, response.getStatusCode().value(), queueUrl, queueItemId);
            return new JenkinsTriggerResult(true, jobName, queueUrl, queueItemId, "Jenkins build queued.");
        } catch (Exception ex) {
            log.error("Failed to trigger Jenkins job '{}': {}", jobName, ex.getMessage());
            throw new IllegalStateException("Failed to trigger Jenkins job '" + jobName + "': " + ex.getMessage(), ex);
        }
    }

    @Override
    public JenkinsTriggerResult triggerMonolithBuild(MonolithBuildRequest request) {
        String jobName = "monolith-deploy-pipeline";

        if (!properties.isEnabled()) {
            log.info("Jenkins integration is disabled; skipping trigger for job '{}'", jobName);
            return new JenkinsTriggerResult(false, jobName, null, null, "Jenkins integration is disabled.");
        }
        if (!StringUtils.hasText(properties.getBaseUrl()) || !StringUtils.hasText(properties.getApiToken())) {
            log.warn("Jenkins base-url or api-token is not configured; cannot trigger '{}'", jobName);
            return new JenkinsTriggerResult(
                    false,
                    jobName,
                    null,
                    null,
                    "Jenkins URL or API token is not configured."
            );
        }

        String baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        String triggerUrl = baseUrl + "/job/" + jobName + "/buildWithParameters";

        HttpHeaders headers = buildAuthHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        applyCsrfCrumbIfAvailable(baseUrl, headers);

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("OPERATION", "deploy");
        form.add("USER_ID", safe(request.userId()));
        form.add("WORKSPACE_ID", safe(request.workspaceId()));
        form.add("PROJECT_NAME", StringUtils.hasText(request.projectName()) ? request.projectName().trim() : "monolith-app");
        form.add("REPO_URL", safe(request.repoUrl()));
        form.add("BRANCH", StringUtils.hasText(request.branch()) ? request.branch().trim() : "main");
        form.add("ROOT_DIR", StringUtils.hasText(request.rootDirectory()) ? request.rootDirectory().trim() : ".");
        form.add("APP_PORT", String.valueOf(request.appPort() > 0 ? request.appPort() : 3000));
        form.add("PLATFORM_DOMAIN", StringUtils.hasText(request.platformDomain())
                ? request.platformDomain().trim()
                : properties.getDefaultPlatformDomain());
        form.add("GITOPS_BRANCH", StringUtils.hasText(request.gitopsBranch())
                ? request.gitopsBranch().trim()
                : "main");
        form.add("TARGET_CLUSTER", safe(request.targetCluster()));
        form.add("ENV_JSON", StringUtils.hasText(request.envJson()) ? request.envJson() : "[]");
        form.add("ENABLE_SONARQUBE_SCAN", String.valueOf(request.enableSonarQubeScan()));
        form.add("ENABLE_TRIVY_SCAN", String.valueOf(request.enableTrivyScan()));
        form.add("UPLOAD_DEFECTDOJO", String.valueOf(request.uploadDefectDojo()));
        form.add("ENABLE_GITOPS_UPDATE", "true");

        try {
            log.info("Triggering Jenkins job '{}' at {} (project='{}', targetCluster='{}', domain='{}')",
                    jobName, triggerUrl, request.projectName(), request.targetCluster(), request.platformDomain());
            ResponseEntity<String> response = restTemplate.exchange(
                    triggerUrl,
                    HttpMethod.POST,
                    new HttpEntity<>(form, headers),
                    String.class
            );
            URI location = response.getHeaders().getLocation();
            String queueUrl = location != null ? location.toString() : null;
            Integer queueItemId = extractQueueItemId(queueUrl);
            log.info("Jenkins job '{}' triggered: HTTP {}, queueItemId={}",
                    jobName, response.getStatusCode().value(), queueItemId);
            return new JenkinsTriggerResult(true, jobName, queueUrl, queueItemId, "Jenkins build queued.");
        } catch (Exception ex) {
            log.error("Failed to trigger Jenkins job '{}': {}", jobName, ex.getMessage());
            throw new IllegalStateException("Failed to trigger Jenkins job '" + jobName + "': " + ex.getMessage(), ex);
        }
    }

    @Override
    public JenkinsTriggerResult triggerMonolithDelete(MonolithDeleteRequest request) {
        return changeMonolith("delete", null, request);
    }

    @Override
    public JenkinsTriggerResult triggerMonolithRollback(MonolithRollbackRequest request) {
        return changeMonolith("rollback", String.valueOf(request.buildNumber()), new MonolithDeleteRequest(
                request.userId(), request.workspaceId(), request.projectName(), request.gitopsBranch(), request.targetCluster()));
    }

    /** The operations that need no source code. */
    private JenkinsTriggerResult changeMonolith(String operation, String imageTag, MonolithDeleteRequest request) {
        String jobName = "monolith-deploy-pipeline";
        if (!properties.isEnabled()) {
            return new JenkinsTriggerResult(false, jobName, null, null, "Jenkins integration is disabled.");
        }
        if (!StringUtils.hasText(properties.getBaseUrl()) || !StringUtils.hasText(properties.getApiToken())) {
            log.warn("Jenkins base-url or api-token is not configured; cannot trigger '{}'", jobName);
            return new JenkinsTriggerResult(false, jobName, null, null, "Jenkins URL or API token is not configured.");
        }

        String baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        HttpHeaders headers = buildAuthHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        applyCsrfCrumbIfAvailable(baseUrl, headers);

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("OPERATION", operation);
        if (imageTag != null) {
            form.add("IMAGE_TAG", imageTag);
        }
        form.add("USER_ID", safe(request.userId()));
        form.add("WORKSPACE_ID", safe(request.workspaceId()));
        form.add("PROJECT_NAME", safe(request.projectName()));
        form.add("GITOPS_BRANCH", StringUtils.hasText(request.gitopsBranch()) ? request.gitopsBranch().trim() : "main");
        form.add("TARGET_CLUSTER", safe(request.targetCluster()));
        form.add("ENABLE_GITOPS_UPDATE", "true");

        try {
            log.info("Triggering Jenkins job '{}' to {} project '{}'", jobName, operation, request.projectName());
            ResponseEntity<String> response = restTemplate.exchange(
                    baseUrl + "/job/" + jobName + "/buildWithParameters",
                    HttpMethod.POST,
                    new HttpEntity<>(form, headers),
                    String.class
            );
            URI location = response.getHeaders().getLocation();
            String queueUrl = location != null ? location.toString() : null;
            return new JenkinsTriggerResult(true, jobName, queueUrl, extractQueueItemId(queueUrl), "Jenkins " + ("delete".equals(operation) ? "cleanup" : operation) + " queued.");
        } catch (Exception ex) {
            log.error("Failed to trigger Jenkins job '{}' to {} project '{}': {}", jobName, operation, request.projectName(), ex.getMessage());
            throw new IllegalStateException("Failed to trigger Jenkins job '" + jobName + "': " + ex.getMessage(), ex);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public JenkinsLogChunk fetchProgressiveLogs(String jobName, Integer queueItemId, Integer buildNumber, long startOffset) {
        String effectiveJob = StringUtils.hasText(jobName) ? jobName.trim() : properties.getMicroserviceJobName();
        if (!properties.isEnabled() || !StringUtils.hasText(properties.getBaseUrl()) || !StringUtils.hasText(properties.getApiToken())) {
            return new JenkinsLogChunk(buildNumber, "", startOffset, false, false, "NOT_CONFIGURED");
        }

        String baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        HttpHeaders headers = buildAuthHeaders();
        Integer resolvedBuild = buildNumber;

        if (resolvedBuild == null && queueItemId != null) {
            try {
                String queueApiUrl = baseUrl + "/queue/item/" + queueItemId + "/api/json";
                ResponseEntity<Map> queueResp = restTemplate.exchange(
                        queueApiUrl, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
                Map<String, Object> body = queueResp.getBody();
                if (body != null) {
                    if (Boolean.TRUE.equals(body.get("cancelled"))) {
                        return new JenkinsLogChunk(null, "Jenkins build was cancelled while queued.\n", startOffset, false, false, "ABORTED");
                    }
                    Object executable = body.get("executable");
                    if (executable instanceof Map<?, ?> execMap && execMap.get("number") instanceof Number num) {
                        resolvedBuild = num.intValue();
                    } else {
                        String why = body.get("why") != null ? String.valueOf(body.get("why")) : "Waiting for an available Jenkins executor...";
                        return new JenkinsLogChunk(null, "", startOffset, true, true, why);
                    }
                }
            } catch (Exception ex) {
                log.debug("Queue item {} lookup failed: {}", queueItemId, ex.getMessage());
                return new JenkinsLogChunk(null, "", startOffset, true, true, "Waiting for Jenkins queue item...");
            }
        }

        if (resolvedBuild == null) {
            return new JenkinsLogChunk(null, "", startOffset, true, true, "Waiting for build number...");
        }

        try {
            String logUrl = baseUrl + "/job/" + effectiveJob + "/" + resolvedBuild + "/logText/progressiveText?start=" + Math.max(0, startOffset);
            ResponseEntity<String> logResp = restTemplate.exchange(
                    logUrl, HttpMethod.GET, new HttpEntity<>(headers), String.class);

            String text = logResp.getBody() != null ? logResp.getBody() : "";
            String textSizeHeader = logResp.getHeaders().getFirst("X-Text-Size");
            long nextOffset = startOffset;
            if (StringUtils.hasText(textSizeHeader)) {
                try {
                    nextOffset = Long.parseLong(textSizeHeader.trim());
                } catch (NumberFormatException ignored) {
                    nextOffset = startOffset + text.length();
                }
            }
            boolean moreData = "true".equalsIgnoreCase(logResp.getHeaders().getFirst("X-More-Data"));

            String result = null;
            if (!moreData) {
                try {
                    String buildApiUrl = baseUrl + "/job/" + effectiveJob + "/" + resolvedBuild + "/api/json?tree=result,building";
                    ResponseEntity<Map> buildResp = restTemplate.exchange(
                            buildApiUrl, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
                    Map<String, Object> buildBody = buildResp.getBody();
                    if (buildBody != null && buildBody.get("result") != null) {
                        result = String.valueOf(buildBody.get("result"));
                    }
                } catch (Exception ex) {
                    log.debug("Could not read the result of {}/{} yet: {}", effectiveJob, resolvedBuild, ex.getMessage());
                }
                // Without a result nobody knows how the build ended, so the caller has to ask again
                moreData = result == null;
            }

            return new JenkinsLogChunk(resolvedBuild, text, nextOffset, moreData, false, result);
        } catch (HttpClientErrorException.NotFound ex) {
            return new JenkinsLogChunk(resolvedBuild, "This build no longer exists in Jenkins.\n", startOffset, false, false, "ABORTED");
        } catch (Exception ex) {
            // Jenkins is slow, restarting or unreachable. That says nothing about the build, which may well still be running.
            log.warn("Failed fetching Jenkins progressive logs for {}/{}: {}", effectiveJob, resolvedBuild, ex.getMessage());
            return new JenkinsLogChunk(resolvedBuild, "", startOffset, true, false, "ERROR");
        }
    }

    /**
     * Read from the build itself. Queue numbers cannot be used for this: Jenkins starts counting again after a restart.
     */
    @Override
    public Optional<String> findBuildWorkspace(String jobName, int buildNumber) {
        if (!properties.isEnabled() || !StringUtils.hasText(properties.getBaseUrl()) || !StringUtils.hasText(properties.getApiToken())) {
            return Optional.empty();
        }
        String baseUrl = properties.getBaseUrl().replaceAll("/+$", "");
        String job = jobName;
        int build = buildNumber;
        // A build started by another build may not carry the workspace, but the first one does.
        for (int level = 0; level < MAX_PARENT_BUILDS; level++) {
            Map<?, ?> body;
            try {
                body = restTemplate.exchange(
                        baseUrl + "/job/{job}/{build}/api/json?tree={tree}", HttpMethod.GET,
                        new HttpEntity<>(buildAuthHeaders()), Map.class, job, build,
                        "actions[parameters[name,value],causes[upstreamProject,upstreamBuild]]").getBody();
            } catch (HttpClientErrorException.NotFound ex) {
                return Optional.empty();
            }
            String parentJob = null;
            int parentBuild = 0;
            for (Map<?, ?> action : objects(body, "actions")) {
                for (Map<?, ?> parameter : objects(action, "parameters")) {
                    if ("WORKSPACE_ID".equals(parameter.get("name")) && parameter.get("value") instanceof String workspace
                            && !workspace.isBlank()) {
                        return Optional.of(workspace.trim());
                    }
                }
                for (Map<?, ?> cause : objects(action, "causes")) {
                    if (cause.get("upstreamProject") instanceof String project && cause.get("upstreamBuild") instanceof Number number) {
                        parentJob = project;
                        parentBuild = number.intValue();
                    }
                }
            }
            if (parentJob == null) {
                return Optional.empty();
            }
            job = parentJob;
            build = parentBuild;
        }
        return Optional.empty();
    }

    private static List<Map<?, ?>> objects(Map<?, ?> parent, String key) {
        if (parent == null || !(parent.get(key) instanceof List<?> items)) {
            return List.of();
        }
        return items.stream().filter(Map.class::isInstance).<Map<?, ?>>map(item -> (Map<?, ?>) item).toList();
    }

    private HttpHeaders buildAuthHeaders() {
        HttpHeaders headers = new HttpHeaders();
        String raw = safe(properties.getUsername()) + ":" + safe(properties.getApiToken());
        String encoded = Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        headers.set(HttpHeaders.AUTHORIZATION, "Basic " + encoded);
        return headers;
    }

    @SuppressWarnings("unchecked")
    private void applyCsrfCrumbIfAvailable(String baseUrl, HttpHeaders targetHeaders) {
        try {
            ResponseEntity<Map> crumbResp = restTemplate.exchange(
                    baseUrl + "/crumbIssuer/api/json",
                    HttpMethod.GET,
                    new HttpEntity<>(buildAuthHeaders()),
                    Map.class
            );
            Map<String, Object> body = crumbResp.getBody();
            if (body != null && body.get("crumbRequestField") != null && body.get("crumb") != null) {
                targetHeaders.set(String.valueOf(body.get("crumbRequestField")), String.valueOf(body.get("crumb")));
            }
        } catch (Exception ex) {
            log.debug("Jenkins CSRF crumb not required or unavailable: {}", ex.getMessage());
        }
    }

    private static Integer extractQueueItemId(String queueUrl) {
        if (!StringUtils.hasText(queueUrl)) {
            return null;
        }
        Matcher m = QUEUE_ITEM_PATTERN.matcher(queueUrl);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String safe(String value) {
        return value != null ? value.trim() : "";
    }

    private static RestTemplate createRestTemplate(boolean bypassSsl) {
        if (!bypassSsl) {
            SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
            f.setConnectTimeout(10_000);
            f.setReadTimeout(30_000);
            return new RestTemplate(f);
        }
        try {
            TrustManager[] trustAll = new TrustManager[]{
                    new X509TrustManager() {
                        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                        public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                        public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                    }
            };
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, trustAll, new java.security.SecureRandom());
            SSLSocketFactory socketFactory = sslContext.getSocketFactory();
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
                @Override
                protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                    if (connection instanceof HttpsURLConnection https) {
                        https.setSSLSocketFactory(socketFactory);
                        https.setHostnameVerifier((hostname, session) -> true);
                    }
                    super.prepareConnection(connection, httpMethod);
                }
            };
            factory.setConnectTimeout(10_000);
            factory.setReadTimeout(30_000);
            return new RestTemplate(factory);
        } catch (Exception ex) {
            return new RestTemplate();
        }
    }
}

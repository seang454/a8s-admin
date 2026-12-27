package co.istad.dbaas.infrastructure.k8s.adapter;

import co.istad.dbaas.infrastructure.k8s.config.GitOpsProperties;
import co.istad.dbaas.service.port.output.GitOpsRepositoryPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Infrastructure Adapter implementing GitOpsRepositoryPort via the GitHub REST Contents API.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GitHubGitOpsRepositoryAdapter implements GitOpsRepositoryPort {

    private static final Pattern GITHUB_REPO_PATTERN =
            Pattern.compile("github\\.com[:/]([^/]+)/([^/.]+?)(?:\\.git)?/?$");

    private final GitOpsProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Override
    public String commitFile(String filePath, String content, String commitMessage) {
        return commitFileToRepo(properties.getRepoUrl(), filePath, content, commitMessage);
    }

    @Override
    public String commitFileToRepo(String repoUrl, String filePath, String content, String commitMessage) {
        String effectiveRepoUrl = StringUtils.hasText(repoUrl) ? repoUrl.trim() : properties.getRepoUrl();
        String token = properties.getGithubToken();
        if (!StringUtils.hasText(token)) {
            throw new IllegalStateException(
                    "GITOPS_GITHUB_TOKEN is not configured on dbaas-command. "
                            + "Set GITOPS_GITHUB_TOKEN (fine-grained GitHub PAT with Contents: Read and write on "
                            + effectiveRepoUrl + ") and restart dbaas-command.");
        }

        String[] ownerRepo = parseOwnerRepo(effectiveRepoUrl);
        String branch = StringUtils.hasText(properties.getDefaultRevision()) ? properties.getDefaultRevision() : "master";
        String apiBase = properties.getGithubApiUrl().replaceAll("/+$", "");
        String encodedPath = encodePathSegments(filePath);
        String contentsUrl = String.format("%s/repos/%s/%s/contents/%s", apiBase, ownerRepo[0], ownerRepo[1], encodedPath);

        try {
            String existingSha = fetchExistingFileSha(contentsUrl, branch, token);

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", commitMessage);
            body.put("content", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
            body.put("branch", branch);
            if (StringUtils.hasText(existingSha)) {
                body.put("sha", existingSha);
            }

            HttpRequest putReq = HttpRequest.newBuilder()
                    .uri(URI.create(contentsUrl))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer " + token.trim())
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(putReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException(
                        "GitHub Contents API returned HTTP " + response.statusCode() + ": " + response.body());
            }

            JsonNode root = objectMapper.readTree(response.body());
            String commitSha = root.path("commit").path("sha").asText("");
            log.info("Committed GitOps values '{}' to {}/{} (branch: {}, commit: {})",
                    filePath, ownerRepo[0], ownerRepo[1], branch, commitSha);
            return commitSha;
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to push GitOps values to GitHub: " + ex.getMessage(), ex);
        }
    }

    @Override
    public void deleteFile(String filePath, String commitMessage) {
        deleteFileFromRepo(properties.getRepoUrl(), filePath, commitMessage);
    }

    @Override
    public void deleteFileFromRepo(String repoUrl, String filePath, String commitMessage) {
        String effectiveRepoUrl = StringUtils.hasText(repoUrl) ? repoUrl.trim() : properties.getRepoUrl();
        String token = properties.getGithubToken();
        if (!StringUtils.hasText(token)) {
            throw new IllegalStateException("GITOPS_GITHUB_TOKEN is not configured on dbaas-command.");
        }

        String[] ownerRepo = parseOwnerRepo(effectiveRepoUrl);
        String branch = StringUtils.hasText(properties.getDefaultRevision()) ? properties.getDefaultRevision() : "master";
        String apiBase = properties.getGithubApiUrl().replaceAll("/+$", "");
        String encodedPath = encodePathSegments(filePath);
        String contentsUrl = String.format("%s/repos/%s/%s/contents/%s", apiBase, ownerRepo[0], ownerRepo[1], encodedPath);

        try {
            String existingSha = fetchExistingFileSha(contentsUrl, branch, token);
            if (!StringUtils.hasText(existingSha)) {
                return;
            }

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("message", commitMessage);
            body.put("sha", existingSha);
            body.put("branch", branch);

            HttpRequest deleteReq = HttpRequest.newBuilder()
                    .uri(URI.create(contentsUrl))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer " + token.trim())
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("Content-Type", "application/json")
                    .method("DELETE", HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(deleteReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                log.info("Deleted GitOps values '{}' from {}/{}", filePath, ownerRepo[0], ownerRepo[1]);
            } else {
                throw new IllegalStateException(
                        "GitHub Contents API returned HTTP " + response.statusCode() + ": " + response.body());
            }
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while deleting GitOps values from GitHub.", ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to delete GitOps values from GitHub: " + ex.getMessage(), ex);
        }
    }

    @Override
    public List<String> listFiles(String repoUrl) {
        String token = properties.getGithubToken();
        if (!StringUtils.hasText(token)) {
            throw new IllegalStateException("GITOPS_GITHUB_TOKEN is not configured on dbaas-command.");
        }
        String[] ownerRepo = parseOwnerRepo(repoUrl);
        String url = String.format("%s/repos/%s/%s/git/trees/%s?recursive=1",
                properties.getGithubApiUrl().replaceAll("/+$", ""), ownerRepo[0], ownerRepo[1],
                URLEncoder.encode(properties.getDefaultRevision(), StandardCharsets.UTF_8));
        try {
            HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer " + token.trim())
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .GET()
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = response.statusCode() == 200 ? objectMapper.readTree(response.body()) : null;
            if (root == null || root.path("truncated").asBoolean()) {
                throw new IllegalStateException("Could not list the GitOps repository (HTTP " + response.statusCode() + ").");
            }
            List<String> paths = new ArrayList<>();
            root.path("tree").forEach(node -> paths.add(node.path("path").asText()));
            return paths;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while listing the GitOps repository.", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not list the GitOps repository: " + ex.getMessage(), ex);
        }
    }

    @Override
    public String getRepoUrl() { return properties.getRepoUrl(); }

    @Override
    public String getSingleDbRepoUrl() { return properties.getSingleDbRepoUrl(); }

    @Override
    public String getDefaultRevision() { return properties.getDefaultRevision(); }

    @Override
    public String getBlueprintsRepoUrl() { return properties.getBlueprintsRepoUrl(); }

    @Override
    public String getHaDbChartPath() { return properties.getHaDbChartPath(); }

    private String fetchExistingFileSha(String contentsUrl, String branch, String token) throws IOException, InterruptedException {
        HttpRequest getReq = HttpRequest.newBuilder()
                .uri(URI.create(contentsUrl + "?ref=" + URLEncoder.encode(branch, StandardCharsets.UTF_8)))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + token.trim())
                .header("X-GitHub-Api-Version", "2022-11-28")
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(getReq, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() == 404) {
            return null;
        }
        if (response.statusCode() != 200) {
            // Treating this as "no such file" would report a delete that never happened.
            throw new IllegalStateException(
                    "GitHub Contents API returned HTTP " + response.statusCode() + ": " + response.body());
        }
        return objectMapper.readTree(response.body()).path("sha").asText(null);
    }

    private String[] parseOwnerRepo(String repoUrl) {
        Matcher matcher = GITHUB_REPO_PATTERN.matcher(repoUrl == null ? "" : repoUrl.trim());
        if (!matcher.find()) {
            throw new IllegalStateException("Cannot parse GitHub owner/repo from a8s.gitops.repo-url: " + repoUrl);
        }
        return new String[]{matcher.group(1), matcher.group(2)};
    }

    private String encodePathSegments(String path) {
        String[] segments = path.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) sb.append("/");
            sb.append(URLEncoder.encode(segments[i], StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }
}

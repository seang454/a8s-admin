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
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Infrastructure Adapter implementing GitOpsRepositoryPort via the GitHub Git Data API, which,
 * unlike the Contents API, can change several files in one commit.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GitHubGitOpsRepositoryAdapter implements GitOpsRepositoryPort {

    private static final Pattern GITHUB_REPO_PATTERN =
            Pattern.compile("github\\.com[:/]([^/]+)/([^/.]+?)(?:\\.git)?/?$");
    private static final int MAX_ATTEMPTS = 4;

    private final GitOpsProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Override
    public String commitChanges(String repoUrl, Map<String, String> changes, String commitMessage) {
        String git = gitApiUrl(repoUrl);
        String branch = encode(getDefaultRevision());
        for (int attempt = 1; ; attempt++) {
            String head = expectOk(send("GET", git + "/ref/heads/" + branch, null)).path("object").path("sha").asText();
            Map<String, String> pending = withoutMissingDeletes(git, head, changes);
            if (pending.isEmpty()) {
                return null;
            }

            String baseTree = expectOk(send("GET", git + "/commits/" + head, null)).path("tree").path("sha").asText();
            String tree = expectOk(send("POST", git + "/trees", Map.of("base_tree", baseTree, "tree", toTree(pending))))
                    .path("sha").asText();
            String commit = expectOk(send("POST", git + "/commits",
                    Map.of("message", commitMessage, "tree", tree, "parents", List.of(head)))).path("sha").asText();

            Response update = send("PATCH", git + "/refs/heads/" + branch, Map.of("sha", commit, "force", false));
            if (update.isOk()) {
                log.info("Committed {} GitOps file(s) to {} ({})", pending.size(), repoUrl, commit);
                return commit;
            }
            // 422: someone else pushed in between, so build the commit again on top of theirs.
            if (update.status() != 422 || attempt == MAX_ATTEMPTS) {
                expectOk(update);
            }
        }
    }

    @Override
    public String readFile(String repoUrl, String path) {
        String encodedPath = Arrays.stream(path.split("/")).map(GitHubGitOpsRepositoryAdapter::encode).collect(Collectors.joining("/"));
        JsonNode file = expectOk(send("GET", gitApiUrl(repoUrl).replaceAll("/git$", "/contents/") + encodedPath
                + "?ref=" + encode(getDefaultRevision()), null));
        return new String(Base64.getMimeDecoder().decode(file.path("content").asText()), StandardCharsets.UTF_8);
    }

    @Override
    public List<String> listFiles(String repoUrl) {
        return listFiles(gitApiUrl(repoUrl), encode(getDefaultRevision()));
    }

    private List<String> listFiles(String git, String revision) {
        JsonNode root = expectOk(send("GET", git + "/trees/" + revision + "?recursive=1", null));
        if (root.path("truncated").asBoolean()) {
            throw new IllegalStateException("The GitOps repository is too large to list.");
        }
        List<String> paths = new ArrayList<>();
        root.path("tree").forEach(node -> paths.add(node.path("path").asText()));
        return paths;
    }

    /** GitHub rejects the whole commit when it deletes a file that is not there. */
    private Map<String, String> withoutMissingDeletes(String git, String head, Map<String, String> changes) {
        if (changes.values().stream().noneMatch(Objects::isNull)) {
            return changes;
        }
        Set<String> existing = new HashSet<>(listFiles(git, head));
        Map<String, String> pending = new LinkedHashMap<>();
        changes.forEach((path, content) -> {
            if (content != null || existing.contains(path)) {
                pending.put(path, content);
            }
        });
        return pending;
    }

    private static List<Map<String, Object>> toTree(Map<String, String> changes) {
        List<Map<String, Object>> tree = new ArrayList<>();
        changes.forEach((path, content) -> {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("path", path);
            node.put("mode", "100644");
            node.put("type", "blob");
            if (content != null) {
                node.put("content", content);
            } else {
                node.put("sha", null); // a null sha deletes the file
            }
            tree.add(node);
        });
        return tree;
    }

    private record Response(int status, String body) {
        boolean isOk() {
            return status >= 200 && status < 300;
        }
    }

    private Response send(String method, String url, Object body) {
        String token = properties.getGithubToken();
        if (!StringUtils.hasText(token)) {
            throw new IllegalStateException(
                    "GITOPS_GITHUB_TOKEN is not configured on dbaas-command. Set it to a GitHub token with "
                            + "Contents: Read and write on both database GitOps repositories, then restart dbaas-command.");
        }
        try {
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8);
            HttpResponse<String> response = httpClient.send(HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer " + token.trim())
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("Content-Type", "application/json")
                    .method(method, publisher)
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(response.statusCode(), response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while talking to GitHub.", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not reach GitHub: " + ex.getMessage(), ex);
        }
    }

    private JsonNode expectOk(Response response) {
        if (!response.isOk()) {
            throw new IllegalStateException("GitHub returned HTTP " + response.status() + ": " + response.body());
        }
        try {
            return objectMapper.readTree(response.body());
        } catch (IOException ex) {
            throw new IllegalStateException("GitHub returned an unreadable answer.", ex);
        }
    }

    private String gitApiUrl(String repoUrl) {
        Matcher matcher = GITHUB_REPO_PATTERN.matcher(repoUrl == null ? "" : repoUrl.trim());
        if (!matcher.find()) {
            throw new IllegalStateException("Cannot parse GitHub owner/repo from: " + repoUrl);
        }
        return String.format("%s/repos/%s/%s/git",
                properties.getGithubApiUrl().replaceAll("/+$", ""), matcher.group(1), matcher.group(2));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public String getRepoUrl() { return properties.getRepoUrl(); }

    @Override
    public String getSingleDbRepoUrl() { return properties.getSingleDbRepoUrl(); }

    @Override
    public String getDefaultRevision() {
        return StringUtils.hasText(properties.getDefaultRevision()) ? properties.getDefaultRevision() : "master";
    }

    @Override
    public String getBlueprintsRepoUrl() { return properties.getBlueprintsRepoUrl(); }

    @Override
    public String getHaDbChartPath() { return properties.getHaDbChartPath(); }

    @Override
    public String getSingleDbChartRoot() { return properties.getSingleDbChartRoot(); }
}

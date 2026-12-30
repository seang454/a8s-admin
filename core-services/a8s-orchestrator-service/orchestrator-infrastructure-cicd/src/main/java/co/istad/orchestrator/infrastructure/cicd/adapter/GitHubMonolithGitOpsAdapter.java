package co.istad.orchestrator.infrastructure.cicd.adapter;

import co.istad.orchestrator.infrastructure.cicd.config.GitOpsProperties;
import co.istad.orchestrator.service.port.output.MonolithGitOpsPort;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Removes apps through the Git Data API of GitHub, so that a delete does not wait for a free place in Jenkins. */
@Component
@RequiredArgsConstructor
@Slf4j
public class GitHubMonolithGitOpsAdapter implements MonolithGitOpsPort {

    private static final Pattern REPOSITORY = Pattern.compile("github\\.com[:/]([^/]+)/([^/]+?)(?:\\.git)?/?$");
    private static final int MAX_ATTEMPTS = 4;

    private final GitOpsProperties properties;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Override
    public Result remove(String workspaceId, String userId, String projectName) {
        if (!StringUtils.hasText(workspaceId) || !StringUtils.hasText(userId) || !StringUtils.hasText(projectName)) {
            throw new IllegalArgumentException("The workspace, the user and the project are needed to find an app in Git.");
        }
        if (!StringUtils.hasText(properties.getGithubToken())) {
            return Result.NOT_CONFIGURED;
        }
        String user = slug(userId, 30);
        String project = slug(projectName, 40);
        String owner = slug(workspaceId, 63) + "/" + user + "/";
        String folder = "apps/" + owner + project + "/";
        String application = "applications/" + owner + project + ".yaml";

        String git = gitApiUrl();
        String branch = URLEncoder.encode(properties.getMonolithRevision(), StandardCharsets.UTF_8);
        for (int attempt = 1; ; attempt++) {
            String head = ok(send("GET", git + "/ref/heads/" + branch, null)).path("object").path("sha").asText();
            JsonNode commit = ok(send("GET", git + "/commits/" + head, null));
            String baseTree = commit.path("tree").path("sha").asText();
            List<Map<String, Object>> deletes = deletes(git, baseTree, folder, application);
            if (deletes.isEmpty()) {
                return Result.ABSENT;
            }
            String tree = ok(send("POST", git + "/trees", Map.of("base_tree", baseTree, "tree", deletes))).path("sha").asText();
            String next = ok(send("POST", git + "/commits", Map.of(
                    "message", "delete(" + user + "/" + project + "): remove monolith resources",
                    "tree", tree, "parents", List.of(head)))).path("sha").asText();
            Answer update = send("PATCH", git + "/refs/heads/" + branch, Map.of("sha", next, "force", false));
            if (update.isOk()) {
                log.info("Removed {}{} from Git ({})", owner, project, next);
                return Result.REMOVED;
            }
            // 422: a deployment was pushed in between, so remove the app on top of it.
            if (update.status() != 422 || attempt == MAX_ATTEMPTS) {
                ok(update);
            }
        }
    }

    private List<Map<String, Object>> deletes(String git, String tree, String folder, String application) {
        JsonNode files = ok(send("GET", git + "/trees/" + tree + "?recursive=1", null));
        if (files.path("truncated").asBoolean()) {
            throw new IllegalStateException("The GitOps repository is too large to list.");
        }
        List<Map<String, Object>> deletes = new ArrayList<>();
        for (JsonNode file : files.path("tree")) {
            String path = file.path("path").asText();
            if ("blob".equals(file.path("type").asText()) && (path.startsWith(folder) || path.equals(application))) {
                Map<String, Object> delete = new LinkedHashMap<>();
                delete.put("path", path);
                delete.put("mode", file.path("mode").asText());
                delete.put("type", "blob");
                delete.put("sha", null); // a null sha deletes the file
                deletes.add(delete);
            }
        }
        return deletes;
    }

    @Override
    public String appName(String userId, String projectName) {
        return slug(slug(projectName, 40) + "-" + slug(userId, 30), 53);
    }

    /** The same as slugify in update-gitops.sh, which chose the names when the app was deployed. */
    static String slug(String raw, int max) {
        StringBuilder name = new StringBuilder();
        for (char c : raw.toCharArray()) {
            char lower = c >= 'A' && c <= 'Z' ? (char) (c + 32) : c;
            boolean allowed = lower >= 'a' && lower <= 'z' || lower >= '0' && lower <= '9';
            if (allowed) {
                name.append(lower);
            } else if (!name.isEmpty() && name.charAt(name.length() - 1) != '-') {
                name.append('-');
            }
        }
        String slug = name.substring(0, Math.min(max, name.length())).replaceAll("-+$", "");
        return slug.isEmpty() ? "x" : slug;
    }

    private record Answer(int status, String body) {
        boolean isOk() {
            return status >= 200 && status < 300;
        }
    }

    private Answer send(String method, String url, Object body) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer " + properties.getGithubToken().trim())
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                    .build(), HttpResponse.BodyHandlers.ofString());
            return new Answer(response.statusCode(), response.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while talking to GitHub.", ex);
        } catch (IOException ex) {
            throw new IllegalStateException("Could not reach GitHub: " + ex.getMessage(), ex);
        }
    }

    private JsonNode ok(Answer answer) {
        if (!answer.isOk()) {
            throw new IllegalStateException("GitHub returned HTTP " + answer.status() + ": " + answer.body());
        }
        try {
            return json.readTree(answer.body());
        } catch (IOException ex) {
            throw new IllegalStateException("GitHub returned an unreadable answer.", ex);
        }
    }

    private String gitApiUrl() {
        Matcher repository = REPOSITORY.matcher(properties.getMonolithRepoUrl().trim());
        if (!repository.find()) {
            throw new IllegalStateException("This is no GitHub repository: " + properties.getMonolithRepoUrl());
        }
        return properties.getGithubApiUrl().replaceAll("/+$", "") + "/repos/" + repository.group(1) + "/" + repository.group(2) + "/git";
    }
}

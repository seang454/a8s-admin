package co.istad.dbaas.infrastructure.k8s.adapter;

import co.istad.dbaas.infrastructure.k8s.config.GitOpsProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GitHubGitOpsRepositoryAdapterTest {

    private static final String REPO = "https://github.com/owner/databases.git";

    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> trees = new ArrayList<>();
    private final List<String> requests = new ArrayList<>();
    private int refUpdateFailures;
    private int readStatus = 200;
    private HttpServer gitHub;
    private GitHubGitOpsRepositoryAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        gitHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gitHub.createContext("/repos/owner/databases/git/", exchange -> {
            String request = exchange.getRequestMethod() + " "
                    + exchange.getRequestURI().getPath().replace("/repos/owner/databases/git/", "");
            requests.add(request);
            byte[] sent = exchange.getRequestBody().readAllBytes();
            int status = request.startsWith("GET") ? readStatus : 201;
            String body = switch (request) {
                case "GET ref/heads/master" -> "{\"object\":{\"sha\":\"head\"}}";
                case "GET commits/head" -> "{\"tree\":{\"sha\":\"base\"}}";
                case "GET trees/head", "GET trees/master" -> "{\"tree\":[{\"path\":\"a.yaml\"},{\"path\":\"b.yaml\"}],\"truncated\":false}";
                case "POST trees" -> {
                    trees.add(json.readTree(sent));
                    yield "{\"sha\":\"tree\"}";
                }
                case "POST commits" -> "{\"sha\":\"commit\"}";
                case "PATCH refs/heads/master" -> {
                    status = refUpdateFailures-- > 0 ? 422 : 200;
                    yield "{}";
                }
                default -> throw new IllegalStateException(request);
            };
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        gitHub.start();
        GitOpsProperties properties = new GitOpsProperties();
        properties.setGithubToken("test-token");
        properties.setGithubApiUrl("http://127.0.0.1:" + gitHub.getAddress().getPort());
        adapter = new GitHubGitOpsRepositoryAdapter(properties);
    }

    @AfterEach
    void tearDown() {
        gitHub.stop(0);
    }

    private static Map<String, String> deletes(String... paths) {
        Map<String, String> changes = new HashMap<>();
        for (String path : paths) changes.put(path, null);
        return changes;
    }

    @Test
    void severalFilesGoIntoOneCommit() {
        assertEquals("commit", adapter.commitChanges(REPO, Map.of("x.yaml", "one", "y.yaml", "two"), "deploy"));

        assertEquals(1, trees.size());
        assertEquals("base", trees.get(0).path("base_tree").asText());
        assertEquals(2, trees.get(0).path("tree").size());
        assertEquals(1, requests.stream().filter("POST commits"::equals).count());
    }

    @Test
    void onlyFilesThatExistAreDeleted() {
        adapter.commitChanges(REPO, deletes("a.yaml", "missing.yaml"), "delete");
        JsonNode deleted = trees.get(0).path("tree");
        assertEquals(1, deleted.size());
        assertEquals("a.yaml", deleted.get(0).path("path").asText());
        assertTrue(deleted.get(0).path("sha").isNull() && deleted.get(0).has("sha"));

        assertNull(adapter.commitChanges(REPO, deletes("missing.yaml"), "delete"));
        assertEquals(1, trees.size());
    }

    @Test
    void retriesWhenSomeoneElsePushedFirst() {
        refUpdateFailures = 2;
        assertEquals("commit", adapter.commitChanges(REPO, Map.of("x.yaml", "one"), "deploy"));
        assertEquals(3, trees.size());

        refUpdateFailures = 100;
        assertThrows(IllegalStateException.class, () -> adapter.commitChanges(REPO, Map.of("x.yaml", "one"), "deploy"));
    }

    @Test
    void aDeleteThatDidNotHappenIsReported() {
        readStatus = 401;
        assertThrows(IllegalStateException.class, () -> adapter.commitChanges(REPO, deletes("a.yaml"), "delete"));
    }
}

package co.istad.orchestrator.infrastructure.cicd.adapter;

import co.istad.orchestrator.infrastructure.cicd.config.GitOpsProperties;
import co.istad.orchestrator.service.port.output.MonolithGitOpsPort.Result;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.*;

class GitHubMonolithGitOpsAdapterTest {

    private static final String USER = "0a1b2c3d-1111-4222-8333-444455556666";
    private static final String OWNER = "ws-shop/0a1b2c3d-1111-4222-8333-444455/";

    private final GitOpsProperties properties = new GitOpsProperties();
    private final GitHubMonolithGitOpsAdapter git = new GitHubMonolithGitOpsAdapter(properties);
    private final List<String> requests = new ArrayList<>();
    private final List<JsonNode> trees = new ArrayList<>();
    private int refusedPushes;
    private boolean broken;
    private HttpServer github;

    @BeforeEach
    void setUp() throws IOException {
        String files = List.of("apps/" + OWNER + "shop/values.yaml", "apps/" + OWNER + "shop/templates/service.yaml",
                        "apps/" + OWNER + "shop-two/values.yaml", "apps/" + OWNER + "namespace.yaml", "applications/" + OWNER + "shop.yaml",
                        "applications/" + OWNER + "shop-two.yaml", "apps/ws-other/0a1b2c3d-1111-4222-8333-444455/shop/values.yaml").stream()
                .map(path -> "{\"path\":\"" + path + "\",\"type\":\"blob\",\"mode\":\"100644\"}").collect(Collectors.joining(","));
        github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/repos/seang454/gitops-monolithic/git/", exchange -> {
            String request = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath().replaceFirst(".*/git/", "");
            requests.add(request);
            byte[] body = exchange.getRequestBody().readAllBytes();
            int status = broken ? 401 : 200;
            String answer = "{\"sha\":\"new\"}";
            if (request.equals("GET ref/heads/master")) {
                answer = "{\"object\":{\"sha\":\"head\"}}";
            } else if (request.equals("GET commits/head")) {
                answer = "{\"tree\":{\"sha\":\"base\"}}";
            } else if (request.equals("GET trees/base")) {
                answer = "{\"tree\":[{\"path\":\"apps/" + OWNER + "shop\",\"type\":\"tree\",\"mode\":\"040000\"}," + files + "]}";
            } else if (request.equals("POST trees")) {
                trees.add(new ObjectMapper().readTree(body));
            } else if (request.startsWith("PATCH") && refusedPushes-- > 0) {
                status = 422;
            }
            assertEquals("Bearer key", exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(status, 0);
            exchange.getResponseBody().write(answer.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        github.start();
        properties.setGithubToken("key");
        properties.setGithubApiUrl("http://127.0.0.1:" + github.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        github.stop(0);
    }

    @Test
    void removesOnlyThisApp() {
        assertEquals(Result.REMOVED, git.remove("ws-shop", USER, "Shop"));
        JsonNode tree = trees.getFirst();
        assertEquals("base", tree.path("base_tree").asText());
        assertEquals(List.of("apps/" + OWNER + "shop/values.yaml", "apps/" + OWNER + "shop/templates/service.yaml", "applications/" + OWNER + "shop.yaml"),
                StreamSupport.stream(tree.path("tree").spliterator(), false).map(file -> file.path("path").asText()).toList());
        tree.path("tree").forEach(file -> assertTrue(file.has("sha") && file.path("sha").isNull()));
        assertEquals("PATCH refs/heads/master", requests.getLast());
    }

    @Test
    void changesNothingWhenTheAppIsNotThere() {
        assertEquals(Result.ABSENT, git.remove("ws-shop", USER, "never-deployed"));
        assertTrue(requests.stream().allMatch(request -> request.startsWith("GET")));
    }

    @Test
    void triesAgainWhenSomebodyElsePushed() {
        refusedPushes = 2;
        assertEquals(Result.REMOVED, git.remove("ws-shop", USER, "shop"));
        assertEquals(3, trees.size());
    }

    @Test
    void saysWhenItCannot() {
        broken = true;
        assertThrows(IllegalStateException.class, () -> git.remove("ws-shop", USER, "shop"));
        assertThrows(IllegalArgumentException.class, () -> git.remove("", USER, "shop"));
        requests.clear();
        properties.setGithubToken(" ");
        assertEquals(Result.NOT_CONFIGURED, git.remove("ws-shop", USER, "shop"));
        assertTrue(requests.isEmpty());
    }

    /** The expected names were made by slugify in update-gitops.sh. */
    @Test
    void namesAppsLikeTheDeployment() {
        assertEquals("fastapi-aimoviestudiov2-testing-0a1b2c3d-1111-4222-83", git.appName(USER, "fastapi-aimoviestudiov2-testing"));
        assertEquals("fastapi-nextjs-aimoviestudiov2-testing-0a1b2c3d-1111", git.appName(USER, "fastapi-nextjs-aimoviestudiov2-testing"));
        assertEquals("my-app-v2", GitHubMonolithGitOpsAdapter.slug("--My  App__v2!--", 40));
        assertEquals("a-b", GitHubMonolithGitOpsAdapter.slug("a--b", 40));
        assertEquals("abc", GitHubMonolithGitOpsAdapter.slug("abc-def", 4));
        assertEquals("x", GitHubMonolithGitOpsAdapter.slug("\u1780\u17b6", 40));
    }
}

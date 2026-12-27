package co.istad.dbaas.infrastructure.k8s.adapter;

import co.istad.dbaas.infrastructure.k8s.config.GitOpsProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class GitHubGitOpsRepositoryAdapterTest {

    private HttpServer gitHub;
    private int lookupStatus = 200;
    private int deleteStatus = 200;
    private int deletes;
    private GitHubGitOpsRepositoryAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        gitHub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gitHub.createContext("/", exchange -> {
            boolean delete = exchange.getRequestMethod().equals("DELETE");
            if (delete) deletes++;
            byte[] body = "{\"sha\":\"abc\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(delete ? deleteStatus : lookupStatus, body.length);
            exchange.getResponseBody().write(body);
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

    @Test
    void deletingAFileThatIsAlreadyGoneSucceeds() {
        lookupStatus = 404;
        assertDoesNotThrow(() -> adapter.deleteFile("db/values.yaml", "delete"));
        assertEquals(0, deletes);
    }

    @Test
    void aDeleteThatDidNotHappenIsReported() {
        lookupStatus = 401;
        assertThrows(IllegalStateException.class, () -> adapter.deleteFile("db/values.yaml", "delete"));

        lookupStatus = 200;
        deleteStatus = 409;
        assertThrows(IllegalStateException.class, () -> adapter.deleteFile("db/values.yaml", "delete"));
    }
}

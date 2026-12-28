package co.istad.orchestrator.infrastructure.cicd.adapter;

import co.istad.orchestrator.infrastructure.cicd.config.JenkinsProperties;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort.JenkinsLogChunk;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A build has only ended when Jenkins says how. Not getting an answer is no result. */
class JenkinsClientAdapterLogTest {

    private volatile int logStatus = 200;
    private volatile boolean stillWriting;
    private volatile int resultStatus = 200;
    private volatile String build = "{\"building\":false,\"result\":\"SUCCESS\"}";
    private HttpServer server;
    private JenkinsClientAdapter adapter;

    @BeforeEach
    void startJenkins() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/job/deploy-microservices/19/", exchange -> {
            boolean log = exchange.getRequestURI().getPath().endsWith("/progressiveText");
            byte[] body = (log ? "line\n" : build).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", log ? "text/plain" : "application/json");
            if (log) {
                exchange.getResponseHeaders().add("X-Text-Size", "105");
                if (stillWriting) exchange.getResponseHeaders().add("X-More-Data", "true");
            }
            exchange.sendResponseHeaders(log ? logStatus : resultStatus, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        JenkinsProperties properties = new JenkinsProperties();
        properties.setEnabled(true);
        properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setUsername("user");
        properties.setApiToken("test-token");
        properties.setBypassSslVerification(false);
        adapter = new JenkinsClientAdapter(properties);
    }

    @AfterEach
    void stopJenkins() {
        server.stop(0);
    }

    private JenkinsLogChunk read() {
        return adapter.fetchProgressiveLogs("deploy-microservices", 7, 19, 100);
    }

    @Test
    void theWorkspaceComesFromTheBuildOrTheOneThatStartedIt() {
        answer("/job/deploy-service/61/", 200, """
                {"actions":[{},{"causes":[{"upstreamProject":"deploy-microservices","upstreamBuild":19}]}]}""");
        build = """
                {"actions":[{"causes":[{}]},{"parameters":[{"name":"WORKSPACE_ID","value":"ws-mine"}]}]}""";
        assertEquals(Optional.of("ws-mine"), adapter.findBuildWorkspace("deploy-microservices", 19));
        assertEquals(Optional.of("ws-mine"), adapter.findBuildWorkspace("deploy-service", 61));

        build = """
                {"actions":[{"parameters":[{"name":"WORKSPACE_ID","value":""}]}]}""";
        assertEquals(Optional.empty(), adapter.findBuildWorkspace("deploy-microservices", 19));
        assertEquals(Optional.empty(), adapter.findBuildWorkspace("deploy-microservices", 404));

        resultStatus = 503;
        assertThrows(RuntimeException.class, () -> adapter.findBuildWorkspace("deploy-microservices", 19));
    }

    private void answer(String path, int status, String json) {
        server.createContext(path, exchange -> {
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    @Test
    void aBuildEndsWithTheResultJenkinsGives() {
        assertFalse(read().moreData());
        assertEquals("SUCCESS", read().result());
        build = "{\"building\":false,\"result\":\"FAILURE\"}";
        assertEquals("FAILURE", read().result());
        stillWriting = true;
        assertTrue(read().moreData());
    }

    @Test
    void noAnswerIsAskedAgainFromTheSamePlace() {
        for (int error : new int[]{500, 502, 503, 524, 401}) {
            logStatus = error;
            assertTrue(read().moreData(), "HTTP " + error);
            assertEquals(100, read().nextOffset());
        }
        server.stop(0);
        assertTrue(read().moreData());
        assertEquals(19, read().buildNumber());
    }

    @Test
    void aCompleteLogWithoutAResultIsNotTheEnd() {
        build = "{\"building\":true,\"result\":null}";
        assertTrue(read().moreData());
        resultStatus = 503;
        JenkinsLogChunk chunk = read();
        assertTrue(chunk.moreData());
        assertEquals("line\n", chunk.text());
        assertEquals(105, chunk.nextOffset()); // so the same lines are not shown twice
    }

    @Test
    void aDeletedBuildIsOver() {
        logStatus = 404;
        assertFalse(read().moreData());
        assertEquals("ABORTED", read().result());
    }
}

package co.istad.orchestrator.infrastructure.cicd.adapter;

import co.istad.orchestrator.infrastructure.cicd.config.JenkinsProperties;
import co.istad.orchestrator.service.port.output.JenkinsPipelinePort;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JenkinsClientAdapterDeleteTest {

    private static final String JOB_PATH = "/job/monolith-deploy-pipeline/buildWithParameters";

    private final AtomicReference<String> posted = new AtomicReference<>();
    private volatile int status = 201;
    private HttpServer server;
    private JenkinsClientAdapter adapter;

    @BeforeEach
    void startJenkins() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            if (JOB_PATH.equals(exchange.getRequestURI().getPath())) {
                posted.set(new String(body, StandardCharsets.UTF_8));
                exchange.getResponseHeaders().add("Location", "http://jenkins/queue/item/42/");
                exchange.sendResponseHeaders(status, -1);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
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

    private JenkinsPipelinePort.JenkinsTriggerResult delete() {
        return adapter.triggerMonolithDelete(new JenkinsPipelinePort.MonolithDeleteRequest(
                "da9e248e-0074", "ws-seang-da9e24", "reactjs-devop8-template", "main", "cluster-1"));
    }

    @Test
    void asksThePipelineToDeleteTheProject() {
        JenkinsPipelinePort.JenkinsTriggerResult result = delete();

        Map<String, String> form = new TreeMap<>();
        for (String pair : posted.get().split("&")) {
            String[] parts = pair.split("=", 2);
            form.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        assertEquals(new TreeMap<>(Map.of(
                "OPERATION", "delete",
                "USER_ID", "da9e248e-0074",
                "WORKSPACE_ID", "ws-seang-da9e24",
                "PROJECT_NAME", "reactjs-devop8-template",
                "GITOPS_BRANCH", "main",
                "TARGET_CLUSTER", "cluster-1",
                "ENABLE_GITOPS_UPDATE", "true")), form);
        assertTrue(result.triggered());
        assertEquals(42, result.queueItemId());
    }

    @Test
    void failsLoudlyWhenJenkinsRefuses() {
        status = 500;
        assertThrows(IllegalStateException.class, this::delete);
    }
}

package co.istad.workspace.application.rest;

import co.istad.workspace.domain.aggregate.ProjectAggregate;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A project is live when visitors can use every service, not only when every copy has started. */
class MicroserviceReadinessTest {

    private volatile String gateway;
    private HttpServer clusterService;
    private MicroserviceCanvasController controller;

    @BeforeEach
    void setUp() throws Exception {
        clusterService = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        clusterService.createContext("/", exchange -> {
            byte[] body = ("{\"reachable\":true,\"deployments\":[" + gateway
                    + ",{\"name\":\"shop-orders\",\"ready\":\"1/1\",\"status\":\"Ready\"}]}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        clusterService.start();
        Constructor<?> constructor = MicroserviceCanvasController.class.getDeclaredConstructors()[0];
        controller = (MicroserviceCanvasController) constructor.newInstance(
                Arrays.stream(constructor.getParameterTypes()).map(Mockito::mock).toArray());
        ReflectionTestUtils.setField(controller, "clusterServiceUrl",
                "http://127.0.0.1:" + clusterService.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        clusterService.stop(0);
    }

    private Map<String, Object> readiness(String ready, String status) {
        gateway = "{\"name\":\"shop-gateway\",\"ready\":\"" + ready + "\",\"status\":\"" + status + "\"}";
        ProjectAggregate project = mock(ProjectAggregate.class);
        when(project.getId()).thenReturn(UUID.randomUUID());
        when(project.getName()).thenReturn("shop");
        return ReflectionTestUtils.invokeMethod(controller, "buildLiveReadiness", project, "ws-shop",
                List.<Map<String, Object>>of(Map.of("name", "gateway"), Map.of("name", "orders")), "Bearer token");
    }

    @Test
    void moreCopiesOnTheirWayDoNotMakeALiveProjectPending() {
        Map<String, Object> scaling = readiness("3/4", "Progressing");
        assertEquals(true, scaling.get("ready"));
        assertEquals(2, scaling.get("readyServices"));
    }

    @Test
    void aServiceWithoutAWorkingCopyKeepsTheProjectPending() {
        Map<String, Object> down = readiness("0/1", "Progressing");
        assertEquals(false, down.get("ready"));
        assertEquals(1, down.get("readyServices"));
    }
}

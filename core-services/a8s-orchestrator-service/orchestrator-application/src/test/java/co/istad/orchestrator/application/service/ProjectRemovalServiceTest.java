package co.istad.orchestrator.application.service;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.application.service.ProjectRemovalService.Removal;
import co.istad.orchestrator.application.service.ProjectRemovalService.State;
import co.istad.orchestrator.application.service.ProjectRemovalService.View;
import co.istad.orchestrator.service.port.output.MonolithGitOpsPort;
import co.istad.orchestrator.service.port.output.MonolithGitOpsPort.Result;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectRemovalServiceTest {

    private final UUID id = UUID.randomUUID();
    private final UUID cluster = UUID.randomUUID();
    private final Authentication user = new TestingAuthenticationToken("user", "n/a");
    private final MonolithGitOpsPort git = mock(MonolithGitOpsPort.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
    private final ProjectRemovalService removals = new ProjectRemovalService(git, guard);
    private boolean reachable = true;
    private String runningApp = "shop-user";
    private String asked;
    private HttpServer clusters;

    @BeforeEach
    void setUp() throws IOException {
        clusters = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        clusters.createContext("/api/v1/clusters/namespace-pods", exchange -> {
            asked = exchange.getRequestURI().getQuery() + " " + exchange.getRequestHeaders().getFirst("Authorization");
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(("{\"reachable\":" + reachable + ",\"pods\":[{\"name\":\"p\",\"labels\":"
                    + "{\"app.kubernetes.io/instance\":\"" + runningApp + "\"}}]}").getBytes());
            exchange.close();
        });
        clusters.start();
        ReflectionTestUtils.setField(removals, "clusterServiceUrl", "http://127.0.0.1:" + clusters.getAddress().getPort());
        when(guard.canAccessNamespace("ws", user)).thenReturn(true);
        when(git.appName("user", "shop")).thenReturn("shop-user");
        when(git.remove(any(), any(), any())).thenReturn(Result.REMOVED);
    }

    @AfterEach
    void tearDown() {
        clusters.stop(0);
    }

    private List<View> list() {
        return removals.list(user, "Bearer t");
    }

    private void remove() {
        removals.removeMonolith(id, "user", "ws", "shop", "cluster-" + cluster);
    }

    @Test
    void isRemovingUntilItsPodsAreGone() {
        remove();
        assertEquals(State.REMOVING, list().getFirst().state());
        assertNull(list().getFirst().message());
        assertEquals("namespace=ws&clusterId=" + cluster + " Bearer t", asked);
        runningApp = "another-app";
        assertTrue(list().isEmpty());
        runningApp = "shop-user";
        assertTrue(list().isEmpty(), "gone is gone");
    }

    @Test
    void doesNotCallAnAppGoneThatItCannotSee() {
        remove();
        reachable = false;
        assertEquals(State.REMOVING, list().getFirst().state());
        assertNotNull(list().getFirst().message());
    }

    @Test
    void waitsForJenkinsWithoutTheKeyOrWhenGitFails() {
        when(git.remove(any(), any(), any())).thenReturn(Result.NOT_CONFIGURED).thenThrow(new IllegalStateException("401"));
        for (int i = 0; i < 2; i++) {
            assertFalse(removals.removeMonolith(id, "user", "ws", "shop", ""));
            assertEquals(State.WAITING, list().getFirst().state());
        }
        removals.cleanupEnded(id, null);
        assertEquals(State.REMOVING, list().getFirst().state());
    }

    @Test
    void showsAProblemOnlyWhenTheAppStays() {
        remove();
        removals.cleanupEnded(id, "The images could not be deleted.");
        assertEquals(State.REMOVING, list().getFirst().state());

        removals.removeMicroservices(id, "ws", "shop", "");
        assertEquals(State.WAITING, list().getFirst().state());
        removals.cleanupEnded(id, "It failed.");
        assertEquals("It failed.", list().getFirst().message());
        assertEquals(State.FAILED, list().getFirst().state());
        removals.cleanupEnded(id, null);
        assertTrue(list().isEmpty());
    }

    @Test
    void saysWhenItTakesTooLongAndForgetsItOneDay() {
        removals.track(new Removal(id, "shop", "ws", "", "shop-user", Instant.now().minus(Duration.ofMinutes(20)), true, null));
        assertEquals(State.FAILED, list().getFirst().state());
        removals.track(new Removal(id, "shop", "ws", "", "shop-user", Instant.now().minus(Duration.ofHours(3)), true, null));
        assertTrue(list().isEmpty());
    }

    @Test
    void isNobodyElsesBusinessAndEndsWithANewDeployment() {
        remove();
        when(guard.canAccessNamespace("ws", user)).thenReturn(false, true);
        assertTrue(list().isEmpty());
        assertEquals(1, list().size());
        removals.deployed("ws", "user", "shop");
        assertTrue(list().isEmpty());
    }
}

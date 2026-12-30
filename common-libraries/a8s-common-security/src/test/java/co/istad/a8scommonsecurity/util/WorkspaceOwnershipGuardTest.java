package co.istad.a8scommonsecurity.util;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceOwnershipGuardTest {

    private static final String MY_CLUSTER = "87c87dd4-e2c3-4ebd-8905-d9367df4c34a";
    private static final String THEIR_CLUSTER = "f9d11abb-d4d9-4d4b-b448-f95051e24352";
    private static final String SHARED_CLUSTER = "438007b9-d7cf-498a-8d52-f4c2cd5b5ae4";
    private static final String MY_WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

    private HttpServer gateway;
    private volatile int status = 200;
    private volatile String sharedClusterState = "\"status\":\"ACTIVE\",\"planTierTag\":\"ALL\"";
    private WorkspaceOwnershipGuard guard;
    private final Authentication user = caller("ROLE_USER");

    @BeforeEach
    void startGateway() throws Exception {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/", exchange -> {
            String body = exchange.getRequestURI().getPath().equals("/api/v1/clusters")
                    ? "[{\"id\":\"" + MY_CLUSTER + "\",\"ownershipType\":\"BYOC\"},{\"id\":\"" + SHARED_CLUSTER + "\",\"ownershipType\":\"MANAGED\"," + sharedClusterState + "}]"
                    : "[{\"id\":\"" + MY_WORKSPACE_ID + "\",\"namespace\":\"ws-mine\"}]";
            byte[] response = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        gateway.start();
        guard = new WorkspaceOwnershipGuard("http://127.0.0.1:" + gateway.getAddress().getPort());
    }

    @AfterEach
    void stopGateway() {
        gateway.stop(0);
    }

    private static Authentication caller(String role) {
        Jwt jwt = Jwt.withTokenValue("token").header("alg", "none").subject(UUID.randomUUID().toString()).build();
        return new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList(role));
    }

    @Test
    void onlyClustersOfferedToTheCallerCanBeUsed() {
        assertTrue(guard.canUseCluster(MY_CLUSTER, user));
        assertTrue(guard.canUseCluster("cluster-" + MY_CLUSTER.toUpperCase(), user));
        assertFalse(guard.canUseCluster(THEIR_CLUSTER, user));
        assertFalse(guard.canUseCluster("in-cluster", user));
        assertFalse(guard.canUseCluster(null, user));
        assertTrue(guard.canUseCluster(THEIR_CLUSTER, caller("ROLE_ADMIN")));
    }

    @Test
    void aSharedClusterCanBeUsedButIsNotOwned() {
        assertTrue(guard.canUseCluster(SHARED_CLUSTER, user));
        assertFalse(guard.ownsCluster(SHARED_CLUSTER, user));
        assertTrue(guard.ownsCluster(MY_CLUSTER, user));
        assertFalse(guard.ownsCluster(THEIR_CLUSTER, user));
        assertFalse(guard.ownsCluster(" ", user));
        assertTrue(guard.ownsCluster(SHARED_CLUSTER, caller("ROLE_ADMIN")));
        status = 503;
        assertFalse(guard.ownsCluster(MY_CLUSTER, user));
    }

    @Test
    void whoeverChoosesNoClusterGetsARunningSharedOne() {
        assertEquals(Optional.of("cluster-" + SHARED_CLUSTER), guard.findSharedCluster(user));
        for (String notUsable : new String[]{
                "\"status\":\"DISCONNECTED\",\"planTierTag\":\"ALL\"", "\"status\":\"ACTIVE\",\"planTierTag\":\"SELL\""}) {
            sharedClusterState = notUsable;
            assertEquals(Optional.empty(), guard.findSharedCluster(user));
        }
    }

    @Test
    void aDeploymentNeedsBothTheWorkspaceAndTheCluster() {
        assertEquals(Optional.empty(), guard.findDeploymentRefusal("ws-mine", "cluster-" + MY_CLUSTER, user));
        assertEquals(Optional.empty(), guard.findDeploymentRefusal(MY_WORKSPACE_ID, "", user));
        assertTrue(guard.findDeploymentRefusal("ws-theirs", MY_CLUSTER, user).orElseThrow().contains("workspace"));
        assertTrue(guard.findDeploymentRefusal("ws-mine", THEIR_CLUSTER, user).orElseThrow().contains("cluster"));
        assertTrue(guard.findDeploymentRefusal(null, MY_CLUSTER, user).isPresent());
    }

    @Test
    void nothingIsAllowedWhenTheListsCannotBeRead() {
        status = 503;
        assertFalse(guard.canUseCluster(MY_CLUSTER, user));
        assertTrue(guard.findDeploymentRefusal("ws-mine", null, user).isPresent());
    }
}

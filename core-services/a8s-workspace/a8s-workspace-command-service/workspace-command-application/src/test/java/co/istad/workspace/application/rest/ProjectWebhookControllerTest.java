package co.istad.workspace.application.rest;

import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ProjectWebhookControllerTest {

    private static final int WAIT = 3_000;

    @TempDir
    Path home;
    private String realHome;
    private final UUID id = UUID.randomUUID();
    private final Authentication admin = new TestingAuthenticationToken("admin", "n/a", "ROLE_ADMIN");
    private final GetProjectUseCase projects = mock(GetProjectUseCase.class);
    private final MicroserviceCanvasController microservices = mock(MicroserviceCanvasController.class);
    private final ProjectSettingsController monoliths = mock(ProjectSettingsController.class);
    private ProjectWebhookController controller;
    private ProjectAggregate project;

    @BeforeEach
    void setUp() {
        // The settings of all webhooks are kept in the home folder; the real ones must not be touched.
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        controller = new ProjectWebhookController(projects, microservices, monoliths, new ObjectMapper());
        assertTrue(((Path) ReflectionTestUtils.getField(controller, "webhookStoreFile")).startsWith(home));
        ReflectionTestUtils.setField(controller, "internalWebhookKey", "key");
        givenProject("MONOLITHIC");
        when(monoliths.redeployAfterPush(any(), any(), any())).thenReturn(ResponseEntity.accepted().body(Map.of("triggered", true)));
        when(microservices.triggerWebhookRedeploy(any(), any(), any())).thenReturn(ResponseEntity.accepted().body(Map.of()));
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", realHome);
    }

    private void givenProject(String kind) {
        project = ProjectAggregate.builder().id(id).userUuid(UUID.randomUUID()).name("shop").architectureType(kind)
                .repoUrl("https://github.com/x/shop").branch("main").build();
        when(projects.getProjectById(id)).thenReturn(Optional.of(project));
    }

    private String configure(String trigger) {
        Map<String, Object> body = controller.configureWebhook(id, new ProjectWebhookController.ConfigureWebhookRequest(
                "shop-webhook", "main", true, trigger, "", "BOTH", null), admin).getBody();
        return ((Map<?, ?>) body.get("webhook")).get("secret").toString();
    }

    private ResponseEntity<Map<String, Object>> push(String secret, String event, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        return controller.receiveGitWebhook(id, event, signature, null, null, payload);
    }

    private String lastDelivery() {
        return String.valueOf(controller.getWebhook(id, admin).getBody().get("lastDeliveryStatus"));
    }

    @Test
    void aPushRedeploysAMonolith() throws Exception {
        assertEquals(202, push(configure("BRANCH"), "push", "{\"ref\":\"refs/heads/main\"}").getStatusCode().value());
        verify(monoliths, timeout(WAIT)).redeployAfterPush(project, "main", "key");
        verifyNoInteractions(microservices);
        assertEquals("triggered (main)", lastDelivery());
    }

    @Test
    void microservicesStillGoTheirOwnWay() throws Exception {
        givenProject("MICROSERVICES");
        push(configure("BRANCH"), "push", "{\"ref\":\"refs/heads/main\"}");
        verify(microservices, timeout(WAIT)).triggerWebhookRedeploy(id, "main", "key");
        verifyNoInteractions(monoliths);
    }

    @Test
    void aTagIsBuiltInReleaseMode() throws Exception {
        String secret = configure("RELEASE");
        push(secret, "push", "{\"ref\":\"refs/heads/main\"}");
        push(secret, "push", "{\"ref\":\"refs/tags/v1.0\"}");
        verify(monoliths, timeout(WAIT)).redeployAfterPush(project, "refs/tags/v1.0", "key");
        verify(monoliths, times(1)).redeployAfterPush(any(), any(), any());
    }

    @Test
    void nothingIsBuiltForOtherBranchesOrAWrongSignature() throws Exception {
        String secret = configure("BRANCH");
        assertEquals("ignored", push(secret, "push", "{\"ref\":\"refs/heads/other\"}").getBody().get("status"));
        assertEquals(401, push("wrong", "push", "{\"ref\":\"refs/heads/main\"}").getStatusCode().value());
        verify(monoliths, after(300).never()).redeployAfterPush(any(), any(), any());
        assertEquals("ignored (branch other != main)", lastDelivery());
    }

    @Test
    void aBuildThatDidNotStartIsShownAndKept() throws Exception {
        when(monoliths.redeployAfterPush(eq(project), any(), any()))
                .thenReturn(ResponseEntity.accepted().body(Map.of("triggered", false, "message", "Jenkins is off.")));
        push(configure("BRANCH"), "push", "{\"ref\":\"refs/heads/main\"}");
        for (int i = 0; i < 30 && !lastDelivery().startsWith("failed"); i++) {
            Thread.sleep(100);
        }
        assertEquals("failed (Jenkins is off.)", lastDelivery());
        assertTrue(Files.readString(home.resolve(".a8s/webhooks.json")).contains("Jenkins is off."));
    }
}

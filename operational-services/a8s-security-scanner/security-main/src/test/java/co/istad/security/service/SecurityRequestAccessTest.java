package co.istad.security.service;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.security.application.rest.ProjectSecurityReportController;
import co.istad.security.service.port.input.SecurityPostureUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SecurityRequestAccessTest {

    private final SecurityPostureUseCase security = mock(SecurityPostureUseCase.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
    private final UUID project = UUID.randomUUID();
    private final JwtAuthenticationToken user = new JwtAuthenticationToken(Jwt.withTokenValue("t").header("alg", "none")
            .subject(UUID.randomUUID().toString()).build(), AuthorityUtils.createAuthorityList("ROLE_USER"));

    private int request(String clusterId) {
        var controller = mock(ProjectSecurityReportController.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(controller, "securityPostureUseCase", security);
        ReflectionTestUtils.setField(controller, "workspaceOwnershipGuard", guard);
        when(guard.canAccessProject(project, user)).thenReturn(true);
        return controller.requestClusterSecurityAddon(project, Map.of("clusterId", clusterId), user).getStatusCode().value();
    }

    @Test
    void aRepeatedRequestIsAnsweredWithTheReason() {
        when(guard.ownsCluster("mine", user)).thenReturn(true);
        when(security.requestClusterSecurityAddon(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("Security is already requested for this cluster."));
        assertThat(request("mine")).isEqualTo(409);
    }

    @Test
    void onlyTheStateOfAnOwnClusterIsShown() {
        var controller = mock(ProjectSecurityReportController.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(controller, "securityPostureUseCase", security);
        ReflectionTestUtils.setField(controller, "workspaceOwnershipGuard", guard);
        when(guard.canAccessProject(project, user)).thenReturn(true);
        when(guard.ownsCluster("mine", user)).thenReturn(true);
        controller.getWorkspacePosture(project, "", "", "mine", user);
        verify(security).getWorkspacePosture(any(), any(), eq("mine"));
        controller.getWorkspacePosture(project, "", "", "somebody-elses", user);
        verify(security).getWorkspacePosture(any(), any(), eq(""));
    }

    @Test
    void onlyOwnClustersCanBeRequested() {
        when(guard.ownsCluster("mine", user)).thenReturn(true);
        assertThat(request("shared")).isEqualTo(403);
        assertThat(request("")).isEqualTo(403);
        verifyNoInteractions(security);
        assertThat(request("mine")).isEqualTo(201);
        verify(security).requestClusterSecurityAddon(any(), eq("mine"), any(), any(), any(), any(), any());
    }
}

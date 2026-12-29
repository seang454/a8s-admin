package co.istad.security.service;

import co.istad.security.service.port.output.SecurityPostureRepositoryPort;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClusterSecurityRecordTest {

    private final SecurityPostureRepositoryPort repository = mock(SecurityPostureRepositoryPort.class);
    private final SecurityPostureApplicationServiceImpl service = service();

    private SecurityPostureApplicationServiceImpl service() {
        var service = mock(SecurityPostureApplicationServiceImpl.class, CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "repositoryPort", repository);
        return service;
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE,true", "INSTALLED_HIDDEN,true", "FAILED,true", "FAILED,false", "DECLINED,false", "NOT_INSTALLED,false"})
    void oldRowsCanBeDeleted(String status, boolean clusterGone) {
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.of(Map.of("status", status)));
        service.deleteClusterSecurityRecord("c", clusterGone);
        verify(repository).deleteClusterSecurityAddon("c");
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE", "INSTALLED_HIDDEN", "INSTALLING", "UNINSTALLING"})
    void aClusterThatMayStillHaveTheToolsIsNotForgotten(String status) {
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.of(Map.of("status", status)));
        assertThatThrownBy(() -> service.deleteClusterSecurityRecord("c", false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Uninstall them first");
        verify(repository, never()).deleteClusterSecurityAddon(any());
    }

    private Map<String, Object> request(Map<String, Object> existing) {
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.ofNullable(existing));
        when(repository.saveClusterSecurityAddon(any())).thenAnswer(call -> call.getArgument(0));
        return service.requestClusterSecurityAddon("ws-shop", "c", "client", "BYOK", "anna", "1", "");
    }

    @ParameterizedTest
    @CsvSource({"REQUESTED,already requested", "INSTALLING,already set up", "INSTALLED_HIDDEN,already set up", "ACTIVE,already set up", "UNINSTALLING,being removed"})
    void aSecondRequestIsRefused(String status, String reason) {
        assertThatThrownBy(() -> request(Map.of("status", status))).isInstanceOf(IllegalStateException.class).hasMessageContaining(reason);
        verify(repository, never()).saveClusterSecurityAddon(any());
    }

    @Test
    void afterANoTheClientWaitsOneDay() {
        String justNow = Instant.now().minusSeconds(3600).toString();
        assertThatThrownBy(() -> request(Map.of("status", "DECLINED", "declinedAt", justNow))).hasMessageContaining("24 hours");
        assertThat(request(Map.of("status", "DECLINED", "declinedAt", "2026-12-14T04:40:55Z"))).containsEntry("status", "REQUESTED")
                .containsEntry("declinedAt", "");
        assertThat(request(Map.of("status", "FAILED"))).containsEntry("status", "REQUESTED");
        assertThat(request(null)).containsEntry("status", "REQUESTED").containsEntry("workspaceNamespace", "ws-shop");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theClientSeesTheSameClusterAsTheAdmin() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "imageSignaturePort",
                mock(co.istad.security.service.port.output.ImageSignaturePort.class));
        when(repository.findPolicyComplianceByNamespace(any())).thenReturn(Optional.empty());
        // An old refusal of the workspace, and a cluster the admin set up without a request
        when(repository.findClusterSecurityAddonByWorkspace("ws-shop")).thenReturn(Optional.of(Map.of("status", "DECLINED")));
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.of(Map.of("status", "ACTIVE", "clientVisible", true)));
        when(repository.findClusterSecurityAddonByClusterId("new")).thenReturn(Optional.empty());

        assertThat((Map<String, Object>) service.getWorkspacePosture("ws-shop", "", "c").get("addonState"))
                .containsEntry("status", "ACTIVE").containsEntry("clientVisible", true);
        assertThat((Map<String, Object>) service.getWorkspacePosture("ws-shop", "", "new").get("addonState")).containsEntry("status", "NOT_INSTALLED");
        assertThat((Map<String, Object>) service.getWorkspacePosture("ws-shop", "", "").get("addonState")).containsEntry("status", "DECLINED");
    }

    @Test
    void anUnknownRowIsReported() {
        when(repository.findClusterSecurityAddonByClusterId("c")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.deleteClusterSecurityRecord("c", true)).isInstanceOf(NoSuchElementException.class);
    }
}

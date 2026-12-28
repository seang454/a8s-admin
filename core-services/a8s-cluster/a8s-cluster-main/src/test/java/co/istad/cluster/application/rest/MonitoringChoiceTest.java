package co.istad.cluster.application.rest;

import co.istad.cluster.application.agent.AgentSessionRegistry;
import co.istad.cluster.application.agent.AgentWebSocketHandler;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MonitoringChoiceTest {

    private final ClusterAggregate cluster = new ClusterAggregate();

    @ParameterizedTest
    @CsvSource({"103.78.129.232, , 103.78.129.232:30901", " VM1.Example.com , 31000, vm1.example.com:31000"})
    void keepsAPublicAddress(String host, Integer port, String expected) {
        MonitoringChoice.apply(cluster, "thanos_sidecar", host, port);
        assertThat(MonitoringChoice.addressOf(cluster)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.5", "192.168.1.2", "172.20.1.1", "127.0.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0",
            "300.1.1.1", "localhost", "kubernetes.default.svc", "vm.local", "https://vm.example.com", "vm.example.com/x", "1.2.3.4:30901", "a b.com", "\"},{"})
    void refusesAddressesCentralMonitoringCannotUse(String host) {
        assertThatThrownBy(() -> MonitoringChoice.apply(cluster, "thanos_sidecar", host, null)).isInstanceOf(ResponseStatusException.class);
        assertThat(cluster.getSpokeMetricsMode()).isNull();
    }

    @Test
    void remoteWriteNeedsNoAddress() {
        MonitoringChoice.apply(cluster, "thanos_sidecar", "103.78.129.232", null);
        MonitoringChoice.apply(cluster, "remote_write", null, null);
        assertThat(MonitoringChoice.addressOf(cluster)).isNull();
    }

    // Changing it later

    private final UUID owner = UUID.randomUUID();
    private final GetClusterUseCase get = mock(GetClusterUseCase.class);
    private final AgentSessionRegistry agents = mock(AgentSessionRegistry.class);
    private final AgentWebSocketHandler bootstrap = mock(AgentWebSocketHandler.class);
    private final ClusterRepositoryPort repository = mock(ClusterRepositoryPort.class);
    private final ClusterController controller = new ClusterController(null, get, null, null, null, agents, bootstrap, repository, null, null, null);

    private ResponseEntity<?> change(String mode, String host, UUID caller) {
        cluster.setId(UUID.randomUUID());
        cluster.setWorkspaceId(owner);
        if (cluster.getStatus() == null) cluster.setStatus(ClusterStatus.ACTIVE);
        when(get.getClusterById(cluster.getId())).thenReturn(Optional.of(cluster));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
        var jwt = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("t").header("alg", "none")
                .subject(caller.toString()).claim("userUuid", caller.toString()).claim("user_uuid", caller.toString()).build();
        return controller.changeMonitoring(cluster.getId(), new ClusterController.MonitoringRequest(mode, host, null),
                new org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken(jwt));
    }

    @Test
    void switchingRunsTheSetupAgainButANewAddressDoesNot() {
        when(agents.isConnected(any())).thenReturn(true);
        assertThat(change("remote_write", null, owner).getBody())
                .isEqualTo(new ClusterController.MonitoringChange("remote_write", null, true));
        assertThat(change("thanos_sidecar", "103.78.129.232", owner).getBody())
                .isEqualTo(new ClusterController.MonitoringChange("thanos_sidecar", "103.78.129.232:30901", true));
        assertThat(change("thanos_sidecar", "103.78.129.99", owner).getBody())
                .isEqualTo(new ClusterController.MonitoringChange("thanos_sidecar", "103.78.129.99:30901", false));
        verify(bootstrap, times(2)).triggerBootstrap(any(UUID.class));
    }

    @Test
    void aSwitchThatCannotBeAppliedIsNotSaved() {
        assertThat(change("remote_write", null, owner).getStatusCode().value()).isEqualTo(409);
        assertThat(cluster.getSpokeMetricsMode()).isNull();
        verify(repository, never()).save(any());
    }

    @Test
    void onlyTheOwnerCanChangeItAndNotDuringASetup() {
        assertThat(change("remote_write", null, UUID.randomUUID()).getStatusCode().value()).isEqualTo(403);
        assertThat(change("thanos_sidecar", " ", owner).getStatusCode().value()).isEqualTo(400);
        cluster.setStatus(ClusterStatus.BOOTSTRAPPING);
        assertThat(change("remote_write", null, owner).getStatusCode().value()).isEqualTo(409);
        verify(repository, never()).save(any());
    }
}

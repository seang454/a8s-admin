package co.istad.cluster.application.rest;

import co.istad.cluster.application.agent.AgentSessionRegistry;
import co.istad.cluster.application.config.AgentProperties;
import co.istad.cluster.application.rest.AdminClusterController.CreateManagedClusterRequest;
import co.istad.cluster.application.rest.AdminClusterController.UpdateManagedClusterRequest;
import co.istad.cluster.application.scheduler.CentralTargetsScheduler;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.port.input.CreateClusterUseCase;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.CentralMonitoringPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ManagedClusterMonitoringTest {

    private final CreateClusterUseCase create = mock(CreateClusterUseCase.class);
    private final GetClusterUseCase get = mock(GetClusterUseCase.class);
    private final AgentProperties agent = mock(AgentProperties.class);
    private final ClusterRepositoryPort repository = mock(ClusterRepositoryPort.class);
    private final AdminClusterController controller = new AdminClusterController(create, get, null, agent,
            mock(AgentSessionRegistry.class), null, null, null, repository, null,
            new CentralTargetsScheduler(repository, mock(CentralMonitoringPort.class)));
    private final ClusterAggregate cluster = new ClusterAggregate();

    @BeforeEach
    void setUp() {
        cluster.setId(UUID.randomUUID());
        cluster.setName("managed");
        when(agent.getPublicBaseUrl()).thenReturn("https://a8s.example");
        when(create.createManagedAgentCluster(any())).thenReturn(cluster);
        when(get.getClusterById(cluster.getId())).thenReturn(Optional.of(cluster));
        when(get.getAllClusters()).thenReturn(List.of(cluster));
        when(repository.save(any())).thenAnswer(call -> call.getArgument(0));
    }

    private Object listedMode() {
        return controller.listAllClusters(null, null, "", null, null).getBody().get(0).get("spokeMetricsMode");
    }

    @Test
    void theChoiceMadeInTheFormIsSaved() {
        controller.createManagedCluster(new CreateManagedClusterRequest("managed", null, null, null, null, null, "remote_write", null, null));
        assertThat(cluster.getSpokeMetricsMode()).isEqualTo("remote_write");
        assertThat(listedMode()).isEqualTo("remote_write");
    }

    @Test
    void aClusterWithoutAChoiceShowsTheDefaultAndCanBeChanged() {
        assertThat(listedMode()).isEqualTo("thanos_sidecar");
        var response = controller.updateCluster(cluster.getId(), new UpdateManagedClusterRequest(null, null, null, null, "remote_write", null, null));
        assertThat(response.getBody()).containsEntry("spokeMetricsMode", "remote_write");
    }

    @Test
    void otherUpdatesKeepTheChoice() {
        cluster.setSpokeMetricsMode("remote_write");
        controller.updateCluster(cluster.getId(), new UpdateManagedClusterRequest("PAID", null, null, null, null, null, null));
        assertThat(cluster.getSpokeMetricsMode()).isEqualTo("remote_write");
    }

    @Test
    void anUnknownModeIsRefusedBeforeAnythingIsCreated() {
        assertThatThrownBy(() -> controller.createManagedCluster(
                new CreateManagedClusterRequest("managed", null, null, null, null, null, "carrier-pigeon", null, null)))
                .isInstanceOf(ResponseStatusException.class);
        verify(create, never()).createManagedAgentCluster(any());
    }
}

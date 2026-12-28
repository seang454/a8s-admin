package co.istad.cluster.service;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.dto.ClusterCleanupResult;
import co.istad.cluster.service.dto.ClusterRemovalPlan;
import co.istad.cluster.service.exception.ClusterRemovalBlockedException;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import co.istad.cluster.service.port.output.ClusterEventPublisherPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClusterRemovalServiceTest {

    private final ClusterRepositoryPort repository = mock(ClusterRepositoryPort.class);
    private final ClusterBootstrapPort bootstrap = mock(ClusterBootstrapPort.class);
    private final ClusterEventPublisherPort events = mock(ClusterEventPublisherPort.class);
    private final ClusterApplicationServiceImpl service = new ClusterApplicationServiceImpl(repository, events);
    private final ClusterAggregate cluster = new ClusterAggregate();
    private final UUID id = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "clusterBootstrapPort", bootstrap);
        ReflectionTestUtils.setField(service, "dnsServiceUrl", "http://localhost:1");
        cluster.setId(id);
        cluster.setName("test");
        cluster.setStatus(ClusterStatus.ACTIVE);
        when(repository.findById(id)).thenReturn(Optional.of(cluster));
        when(bootstrap.planRemoval(cluster)).thenReturn(
                new ClusterRemovalPlan(true, true, null, List.of(), List.of(), List.of(), List.of(), List.of()));
    }

    @Test
    void theEntryGoesOnlyAfterACompleteCleanup() {
        when(bootstrap.removeInstalledTools(any(), any(), any())).thenReturn(new ClusterCleanupResult(List.of(), List.of()));
        service.deleteCluster(id, Set.of("longhorn"));
        verify(repository, timeout(8000)).deleteById(id);
        verify(bootstrap).removeInstalledTools(any(), org.mockito.ArgumentMatchers.eq(Set.of("longhorn")), any());
        verify(events, timeout(3000)).publishClusterDeleted(cluster);
    }

    @Test
    void anIncompleteCleanupKeepsTheClusterForARetry() throws Exception {
        when(bootstrap.removeInstalledTools(any(), any(), any()))
                .thenReturn(new ClusterCleanupResult(List.of("namespace cert-manager"), List.of()))
                .thenThrow(new IllegalStateException("tunnel closed"));
        for (int attempt = 1; attempt <= 2; attempt++) {
            service.deleteCluster(id, Set.of());
            verify(bootstrap, timeout(5000).times(attempt)).removeInstalledTools(any(), any(), any());
            for (int i = 0; i < 100 && cluster.getStatus() != ClusterStatus.CLEANUP_FAILED; i++) Thread.sleep(20);
            assertThat(cluster.getStatus()).isEqualTo(ClusterStatus.CLEANUP_FAILED);
            Thread.sleep(50);
        }
        verify(repository, never()).deleteById(any());
        verify(events, never()).publishClusterDeleted(any());
    }

    @Test
    void aRefusedRemovalChangesNothing() {
        when(bootstrap.planRemoval(cluster)).thenReturn(ClusterRemovalPlan.unreachable("offline"));
        assertThatThrownBy(() -> service.deleteCluster(id, Set.of())).isInstanceOf(ClusterRemovalBlockedException.class);
        assertThat(cluster.getStatus()).isEqualTo(ClusterStatus.ACTIVE);
        verify(repository, never()).save(any());
        verify(bootstrap, never()).removeInstalledTools(any(), any(), any());
    }

    @Test
    void forgettingAClusterDeletesNothingOnIt() {
        service.forgetCluster(id);
        verify(repository).deleteById(id);
        verify(events, timeout(3000)).publishClusterDeleted(cluster);
        verify(bootstrap, never()).removeInstalledTools(any(), any(), any());
    }

    @Test
    void aRestartDuringRemovalLeavesItRetryable() {
        cluster.setStatus(ClusterStatus.DELETING);
        when(repository.findAll()).thenReturn(List.of(cluster));
        service.markInterruptedRemovals();
        assertThat(cluster.getStatus()).isEqualTo(ClusterStatus.CLEANUP_FAILED);
    }
}

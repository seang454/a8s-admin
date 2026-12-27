package co.istad.cluster.application.scheduler;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecurityPolicySyncSchedulerTest {

    @ParameterizedTest
    @EnumSource(value = ClusterStatus.class, names = {"ACTIVE", "DELETING", "CLEANUP_FAILED"})
    void nothingIsPutBackOnAClusterThatIsBeingRemoved(ClusterStatus status) {
        GetClusterUseCase clusters = mock(GetClusterUseCase.class);
        ClusterBootstrapPort bootstrap = mock(ClusterBootstrapPort.class);
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setStatus(status);
        when(clusters.getAllClusters()).thenReturn(List.of(cluster));
        var scheduler = new SecurityPolicySyncScheduler(clusters, bootstrap);
        ReflectionTestUtils.setField(scheduler, "syncEnabled", true);

        scheduler.syncAllConnectedClusters();

        verify(bootstrap, times(status == ClusterStatus.ACTIVE ? 1 : 0)).syncRegistryPullSecrets(any());
    }
}

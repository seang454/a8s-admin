package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import co.istad.cluster.service.dto.ClusterMetricsStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OpenPortCheckTest {

    private final OpenPortCheck here = new OpenPortCheck() {
        @Override
        protected boolean isAllowed(InetAddress address) {
            return true;
        }
    };

    @Test
    void tellsAnOpenPortFromAClosedOne() throws Exception {
        int port;
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            port = server.getLocalPort();
            assertThat(here.isOpen("127.0.0.1", port)).isTrue();
        }
        assertThat(new OpenPortCheck() {
            @Override
            protected boolean isAllowed(InetAddress address) {
                return true;
            }
        }.isOpen("127.0.0.1", port)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.1.2.3", "192.168.0.1", "172.16.0.1", "169.254.169.254", "100.64.0.1", "0.0.0.0", "224.0.0.1", "::1"})
    void neverConnectsToPrivateMachines(String address) throws Exception {
        assertThat(OpenPortCheck.isPublic(InetAddress.getByName(address))).isFalse();
    }

    @Test
    void aNameThatLeadsToThisMachineIsNotTried() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            assertThat(new OpenPortCheck().isOpen("localhost", server.getLocalPort())).isFalse();
        }
    }

    private ClusterMetricsStatus statusWhenOpen(String mode, ClusterStatus status, boolean enabled) {
        PlatformTelemetryProperties properties = new PlatformTelemetryProperties();
        properties.setCentralThanosEndpoint("http://127.0.0.1:1");
        properties.setCentralPrometheusUrl("http://127.0.0.1:1");
        properties.setCentralEgressIp("203.0.113.77");
        properties.setCheckOpenGrpcPort(enabled);
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setStatus(status);
        cluster.setSpokeMetricsMode(mode);
        cluster.setMetricsHost("vm.example.com");
        var adapter = new CentralMetricsStatusAdapter(properties, new CentralMonitoring(properties));
        ReflectionTestUtils.setField(adapter, "openPort", new OpenPortCheck() {
            @Override
            boolean isOpen(String host, int port) {
                return host.equals("vm.example.com") && port == 30901;
            }
        });
        return adapter.check(cluster);
    }

    @Test
    void theOwnerIsWarnedWithTheOnlyAddressToAllow() {
        ClusterMetricsStatus status = statusWhenOpen("thanos_sidecar", ClusterStatus.ACTIVE, true);
        assertThat(status.openToOthers()).isTrue();
        assertThat(status.allowedIp()).isEqualTo("203.0.113.77");
    }

    @Test
    void nothingIsTriedWithoutAReason() {
        assertThat(statusWhenOpen("remote_write", ClusterStatus.ACTIVE, true).openToOthers()).isFalse();
        assertThat(statusWhenOpen("thanos_sidecar", ClusterStatus.PENDING, true).openToOthers()).isFalse();
        assertThat(statusWhenOpen("thanos_sidecar", ClusterStatus.ACTIVE, false).openToOthers()).isFalse();
    }
}

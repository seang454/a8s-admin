package co.istad.cluster.application.scheduler;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** One record per cluster, pointing to where its apps can really be opened. */
class ClusterDnsTest {

    private static final String WAY_OUT = "103.78.129.249", WAY_IN = "103.78.129.232", NEW = "34.9.9.9";

    private final ClusterBootstrapPort bootstrap = mock(ClusterBootstrapPort.class);
    private final Set<String> open = new TreeSet<>();
    private final List<String> written = new ArrayList<>();
    private final ClusterAggregate cluster = new ClusterAggregate();
    private int dnsStatus = 201;
    private HttpServer dns;
    private SecurityPolicySyncScheduler scheduler;

    @BeforeEach
    void setUp() throws Exception {
        dns = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        dns.createContext("/api/v1/dns-records/cluster-wildcard", exchange -> {
            var body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(exchange.getRequestBody());
            written.add(body.path("clusterDomain").asText() + " " + body.path("targetIp").asText());
            exchange.sendResponseHeaders(dnsStatus, -1);
            exchange.close();
        });
        dns.start();
        scheduler = new SecurityPolicySyncScheduler(mock(GetClusterUseCase.class), bootstrap) {
            @Override
            boolean opens(String ip, int port) {
                return open.contains(ip) || open.contains(ip + ":" + port);
            }
        };
        ReflectionTestUtils.setField(scheduler, "dnsServiceUrl", "http://127.0.0.1:" + dns.getAddress().getPort());
        ReflectionTestUtils.setField(scheduler, "defaultPlatformDomain", "seang.shop");
        cluster.setId(UUID.fromString("422c5b94-6370-4698-9af7-da32aa374a49"));
        cluster.setName("k8s-prod-cluster");
        open.add(WAY_IN);
    }

    @AfterEach
    void tearDown() {
        dns.stop(0);
    }

    private void sync(String... addresses) {
        when(bootstrap.publicAddresses(any())).thenReturn(new LinkedHashSet<>(List.of(addresses)));
        scheduler.syncWildcardDns(cluster);
    }

    @Test
    void theAddressThatAnswersIsUsedAndWrittenOnce() {
        sync(WAY_OUT, WAY_IN);
        sync(WAY_OUT, WAY_IN);
        assertThat(written).containsExactly("c-422c5b94.seang.shop " + WAY_IN);
    }

    @Test
    void theRecordFollowsTheCluster() {
        sync(WAY_IN);
        open.add(NEW);
        sync(NEW, WAY_IN); // the old one still works: nothing to change
        assertThat(written).hasSize(1);
        open.remove(WAY_IN);
        sync(NEW, WAY_IN);
        assertThat(written).containsExactly("c-422c5b94.seang.shop " + WAY_IN, "c-422c5b94.seang.shop " + NEW);
    }

    @Test
    void bothPortsAreBetterThanOne() {
        open.clear();
        open.addAll(Set.of(WAY_OUT + ":443", WAY_IN));
        sync(WAY_OUT, WAY_IN);
        open.remove(WAY_IN);
        sync(WAY_OUT);
        assertThat(written).containsExactly("c-422c5b94.seang.shop " + WAY_IN, "c-422c5b94.seang.shop " + WAY_OUT);
    }

    @Test
    void nothingIsWrittenWithoutAWorkingAddress() {
        sync();
        sync(WAY_OUT);
        assertThat(written).isEmpty();
    }

    @Test
    void aRefusedRecordIsTriedAgain() {
        dnsStatus = 502;
        sync(WAY_IN);
        dnsStatus = 201;
        sync(WAY_IN);
        sync(WAY_IN);
        assertThat(written).hasSize(2);
    }

    @Test
    void theOwnersOwnDomainIsLeftAlone() {
        cluster.setDefaultIngressDomain("apps.client.com");
        sync(WAY_IN);
        cluster.setDefaultIngressDomain("notseang.shop");
        sync(WAY_IN);
        assertThat(written).isEmpty();
        cluster.setDefaultIngressDomain("team.seang.shop");
        sync(WAY_IN);
        assertThat(written).containsExactly("team.seang.shop " + WAY_IN);
    }
}

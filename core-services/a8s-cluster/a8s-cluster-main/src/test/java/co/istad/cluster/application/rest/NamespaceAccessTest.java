package co.istad.cluster.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.cluster.application.agent.AgentSessionRegistry;
import co.istad.cluster.application.agent.ClusterHealthAgentService;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Two customers on the same shared cluster. Each has one namespace, and neither may read the other's. */
class NamespaceAccessTest {

    private final GetClusterUseCase clusters = mock(GetClusterUseCase.class);
    private final AgentSessionRegistry agents = mock(AgentSessionRegistry.class);
    private final ClusterHealthAgentService health = mock(ClusterHealthAgentService.class);
    private final WorkspaceOwnershipGuard guard = mock(WorkspaceOwnershipGuard.class);
    private final PlanEntitlementGuard plans = mock(PlanEntitlementGuard.class);
    private final ClusterController controller =
            new ClusterController(null, clusters, null, null, null, agents, null, null, plans, null, guard);
    private final Authentication anna = caller("ROLE_USER");
    private final Authentication ben = caller("ROLE_USER");
    private final ClusterAggregate shared = cluster("MANAGED", null);

    private static Authentication caller(String role) {
        String id = UUID.randomUUID().toString();
        return new JwtAuthenticationToken(Jwt.withTokenValue("token-of-" + id).header("alg", "none").subject(id)
                .claim("userUuid", id).claim("user_uuid", id).build(), AuthorityUtils.createAuthorityList(role));
    }

    private static ClusterAggregate cluster(String ownership, UUID owner) {
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setName(ownership);
        cluster.setOwnershipType(ownership);
        cluster.setWorkspaceId(owner);
        return cluster;
    }

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "clusterHealthAgentService", health);
        when(agents.isConnected(any())).thenReturn(true);
        when(health.fetchResources(any(), any(), any()))
                .thenAnswer(call -> new ClusterHealthAgentService.K8sResourceListResponse(true, call.getArgument(1), List.of(), null));
        when(health.fetchPodLogs(any(), any(), any(), any(), anyInt())).thenAnswer(call -> new ClusterHealthAgentService.K8sPodLogsResponse(
                true, call.getArgument(1), call.getArgument(2), null, List.of("app"), "private lines of " + call.getArgument(1), null));
        offer(shared);
        when(guard.canAccessNamespace("ws-anna", anna)).thenReturn(true);
        when(guard.canAccessNamespace("ws-ben", ben)).thenReturn(true);
    }

    private void offer(ClusterAggregate... all) {
        when(clusters.getAllClusters()).thenReturn(List.of(all));
        for (ClusterAggregate one : all) when(clusters.getClusterById(one.getId())).thenReturn(Optional.of(one));
    }

    private void readEverything(String namespace, UUID clusterId, Authentication who) {
        controller.getNamespacePods(namespace, clusterId, who);
        controller.getNamespaceReadiness(namespace, clusterId, who);
        controller.getNamespacePodLogs(namespace, "pod", null, 200, clusterId, who);
    }

    @Test
    void nobodyReadsAnotherCustomersNamespace() {
        for (UUID clusterId : new UUID[]{null, shared.getId()}) {
            readEverything("ws-ben", clusterId, anna);
            readEverything("ws-anna", clusterId, ben);
            // The platform's own namespaces hold tokens and logs of everyone
            for (String system : List.of("kube-system", "a8s-system", "argocd", "monitoring")) readEverything(system, clusterId, anna);
        }
        verifyNoInteractions(health);
        assertThat(controller.getNamespacePodLogs("ws-ben", "pod", null, 200, shared.getId(), anna).getBody()).containsEntry("logs", "");
    }

    @Test
    void ownersAndTeamMembersStillReadTheirs() {
        readEverything("ws-anna", null, anna);
        assertThat(controller.getNamespacePodLogs("ws-anna", "pod", null, 200, null, anna).getBody()).containsEntry("logs", "private lines of ws-anna");
        verify(health, atLeastOnce()).fetchPodLogs(eq(shared.getId()), eq("ws-anna"), eq("pod"), any(), anyInt());
        verify(health, atLeastOnce()).fetchResources(eq(shared.getId()), any(), eq("ws-anna"));

        when(guard.canAccessNamespace("ws-anna", ben)).thenReturn(true); // Ben joined Anna's workspace
        int before = mockingDetails(health).getInvocations().size();
        readEverything("ws-anna", null, ben);
        assertThat(mockingDetails(health).getInvocations().size()).isGreaterThan(before);
    }

    @Test
    void aCustomerReadsEverythingOnTheirOwnClusterAndNothingOnAnothers() {
        UUID annaId = UUID.fromString(((JwtAuthenticationToken) anna).getToken().getSubject());
        ClusterAggregate annas = cluster("BYOC", annaId);
        offer(annas);
        readEverything("weather", annas.getId(), ben);
        verifyNoInteractions(health);
        readEverything("weather", annas.getId(), anna);
        verify(health).fetchPodLogs(eq(annas.getId()), eq("weather"), eq("pod"), any(), anyInt());
    }

    @Test
    void theSharedClusterIsStillOfferedForDeployments() {
        shared.setPlanTierTag("SHARED");
        when(plans.getPlanTier(any())).thenReturn("FREE");
        assertThat(controller.getAllClusters(true, null, "createdAt,desc", null, null, anna).getBody())
                .extracting(cluster -> cluster.id()).containsExactly(shared.getId());
        when(plans.getPlanTier(any())).thenReturn("PRO"); // not part of this cluster's plans, as before
        assertThat(controller.getAllClusters(true, null, "createdAt,desc", null, null, anna).getBody()).isEmpty();
    }

    @Test
    void adminsReadEverything() {
        Authentication admin = caller("ROLE_ADMIN");
        when(guard.canAccessNamespace(any(), eq(admin))).thenReturn(true); // what the real check answers for admins
        readEverything("ws-ben", null, admin);
        verify(health).fetchPodLogs(eq(shared.getId()), eq("ws-ben"), eq("pod"), any(), anyInt());
    }
}

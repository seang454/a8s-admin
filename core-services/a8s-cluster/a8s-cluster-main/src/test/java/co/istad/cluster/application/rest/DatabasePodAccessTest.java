package co.istad.cluster.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.cluster.application.agent.AgentSessionRegistry;
import co.istad.cluster.application.agent.DatabaseAccess;
import co.istad.cluster.application.agent.DatabaseJobService;
import co.istad.cluster.application.agent.DatabasePodService;
import co.istad.cluster.application.agent.PodCommandRunner;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.AgentProxyPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Whoever gets a command into a pod can read everything in it. */
class DatabasePodAccessTest {

    private static final String DATABASE = """
            {"metadata":{"name":"shop-0","labels":{"app.kubernetes.io/name":"a8s-mysql"}},
             "spec":{"nodeName":"n1","containers":[{"resources":{"limits":{"cpu":"500m","memory":"1Gi"}}},{"resources":{}}]},
             "status":{"phase":"Running","containerStatuses":[{"ready":true,"restartCount":2}]}}""";
    private static final String APP = "{\"metadata\":{\"name\":\"web-0\",\"labels\":{\"app.kubernetes.io/name\":\"web\"}}}";

    private final GetClusterUseCase clusters = mock(GetClusterUseCase.class);
    private final WorkspaceOwnershipGuard workspaces = mock(WorkspaceOwnershipGuard.class);
    private final AgentSessionRegistry agent = mock(AgentSessionRegistry.class);
    private final PodCommandRunner commands = mock(PodCommandRunner.class);
    private final DatabasePodController controller =
            new DatabasePodController(new DatabaseAccess(clusters, workspaces), new DatabasePodService(agent, commands));
    private final UUID annasId = UUID.randomUUID();
    private final Authentication anna = caller(annasId);
    private final Authentication ben = caller(UUID.randomUUID());
    private final UUID shared = cluster("MANAGED", null);
    private final UUID annas = cluster("BYOC", annasId);

    private static Authentication caller(UUID id) {
        return new JwtAuthenticationToken(Jwt.withTokenValue("token-of-" + id).header("alg", "none").subject(id.toString()).build(),
                AuthorityUtils.createAuthorityList("ROLE_USER"));
    }

    private UUID cluster(String ownership, UUID owner) {
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setOwnershipType(ownership);
        cluster.setWorkspaceId(owner);
        cluster.setAgentToken("key-of-" + cluster.getId());
        when(clusters.getClusterById(cluster.getId())).thenReturn(Optional.of(cluster));
        return cluster.getId();
    }

    @BeforeEach
    void setUp() {
        when(workspaces.canAccessNamespace("ws-anna", anna)).thenReturn(true);
        when(agent.isConnected(any())).thenReturn(true);
        answer("", new AgentProxyPort.K8sApiResponse(404, ""));
        answer("/api/v1/namespaces/ws-anna/pods/shop-0", new AgentProxyPort.K8sApiResponse(200, DATABASE));
        answer("/api/v1/namespaces/ws-anna/pods/web-0", new AgentProxyPort.K8sApiResponse(200, APP));
        answer("/api/v1/namespaces/ws-anna/pods", new AgentProxyPort.K8sApiResponse(200, "{\"items\":[" + DATABASE + "," + APP + "]}"));
        when(commands.run(any(), any(), any(), any(), any(), any())).thenReturn(new PodCommandRunner.Result(0, "ok", null));
    }

    private void answer(String path, AgentProxyPort.K8sApiResponse response) {
        when(agent.sendApiRequest(any(), any(), path.isEmpty() ? any() : eq(path), any(), any())).thenReturn(response);
    }

    private HttpStatus run(UUID cluster, String pod, Authentication caller) {
        return HttpStatus.valueOf(controller.run(
                new DatabasePodController.CommandRequest(cluster, "ws-anna", pod, "mysql", "echo"), caller).getStatusCode().value());
    }

    @Test
    void onlyTheOwnerOfTheNamespaceGetsIn() {
        assertThat(run(shared, "shop-0", ben)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(run(annas, "shop-0", ben)).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.getUsage(shared, "ws-anna", ben).getBody()).containsEntry("reachable", false);
        assertThat(controller.restart(new DatabasePodController.PodRequest(shared, "ws-anna", "shop-0"), ben).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.getLogs(shared, "ws-anna", "shop-0", 10, ben).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(commands, agent);

        assertThat(run(shared, "shop-0", anna)).isEqualTo(HttpStatus.OK);
        assertThat(run(annas, "shop-0", anna)).isEqualTo(HttpStatus.OK);
    }

    private static String disk(String name, String... labels) {
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < labels.length; i += 2) {
            all.append(i == 0 ? "" : ",").append("\"").append(labels[i]).append("\":\"").append(labels[i + 1]).append("\"");
        }
        return "{\"metadata\":{\"name\":\"" + name + "\",\"uid\":\"u-" + name + "\",\"labels\":{" + all + "}}}";
    }

    private List<String> deletedDisks(String release, String engine) {
        org.mockito.Mockito.clearInvocations(agent);
        var answer = controller.deleteDisks(new DatabasePodController.DisksRequest(shared, "ws-anna", release, engine), anna);
        assertThat(answer.getBody().reachable()).isTrue();
        return org.mockito.Mockito.mockingDetails(agent).getInvocations().stream()
                .filter(call -> call.getArguments().length > 2 && "DELETE".equals(call.getArgument(1)))
                .map(call -> call.<String>getArgument(2).replaceFirst(".*/persistentvolumeclaims/", "")).toList();
    }

    @Test
    void deletesOnlyTheDisksOfThisDatabase() {
        String instance = "app.kubernetes.io/instance", name = "app.kubernetes.io/name", operator = "app.kubernetes.io/managed-by";
        String mongo = "percona-server-mongodb-operator";
        answer("/api/v1/namespaces/ws-anna/persistentvolumeclaims", new AgentProxyPort.K8sApiResponse(200, "{\"items\":[" + String.join(",",
                disk("data-shop-0", instance, "shop", name, "a8s-mysql"),
                disk("data-shop-2-0", instance, "shop-2", name, "a8s-mysql"),
                disk("uploads", instance, "shop", name, "web"),
                disk("mongod-0", instance, "shop-mongodb", operator, mongo),
                disk("mongod-1", instance, "shop-mongodb", operator, mongo),
                disk("mongod-other", instance, "shop-2-mongodb", operator, mongo),
                disk("pg-1", "cnpg.io/cluster", "shop-postgresql"),
                disk("cass-1", "cassandra.datastax.com/cluster", "shop-cassandra"),
                disk("redis-0", "app", "shop-redis-leader", "redis_setup_type", "cluster"),
                disk("not-redis", "app", "shop-redis-leader"),
                "{\"metadata\":{\"name\":\"bare\"}}") + "]}"));
        assertThat(controller.findDisks(new DatabasePodController.DisksRequest(shared, "ws-anna", "shop", null), anna).getBody().names())
                .containsExactly("data-shop-0");

        answer("/api/v1/namespaces/ws-anna/secrets/internal-shop-mongodb-users", new AgentProxyPort.K8sApiResponse(200, "{\"metadata\":{}}"));
        when(agent.sendApiRequest(any(), eq("DELETE"), any(), any(), any())).thenReturn(new AgentProxyPort.K8sApiResponse(200, "{}"));
        assertThat(deletedDisks("shop", null)).containsExactly("data-shop-0");
        assertThat(deletedDisks("shop", "POSTGRESQL")).containsExactly("pg-1");
        assertThat(deletedDisks("shop", "REDIS")).containsExactly("redis-0");
        assertThat(deletedDisks("shop", "CASSANDRA")).containsExactly("cass-1");
        assertThat(deletedDisks("sho", null)).isEmpty();
        assertThat(deletedDisks("shop", "MONGODB")).containsExactly("mongod-0", "mongod-1");
        // the operator's own passwords go with the disk
        verify(agent).sendApiRequest(eq(shared), eq("PATCH"), eq("/api/v1/namespaces/ws-anna/secrets/internal-shop-mongodb-users"),
                org.mockito.ArgumentMatchers.contains("\"uid\":\"u-mongod-0\""), eq("application/merge-patch+json"));

        when(agent.sendApiRequest(any(), eq("DELETE"), any(), any(), any())).thenReturn(new AgentProxyPort.K8sApiResponse(503, ""));
        assertThat(controller.deleteDisks(new DatabasePodController.DisksRequest(shared, "ws-anna", "shop", null), anna).getBody().reachable())
                .isFalse();
        org.mockito.Mockito.clearInvocations(agent);
        assertThat(controller.deleteDisks(new DatabasePodController.DisksRequest(shared, "ws-anna", "shop", null), ben).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(agent);
    }

    @Test
    void deletesOrphanedCassandraDatacenterStatefulSetAndSecrets() {
        answer("/api/v1/namespaces/ws-anna/persistentvolumeclaims", new AgentProxyPort.K8sApiResponse(200,
                "{\"items\":[" + disk("server-data-shop-0", "cassandra.datastax.com/cluster", "shop-cassandra") + "]}"));
        answer("/apis/cassandra.datastax.com/v1beta1/namespaces/ws-anna/cassandradatacenters", new AgentProxyPort.K8sApiResponse(200,
                "{\"items\":[{\"metadata\":{\"name\":\"dc1\",\"labels\":{\"k8ssandra.io/cluster-name\":\"shop-cassandra\"}},\"spec\":{\"clusterName\":\"shop-cassandra\"}}]}"));
        answer("/apis/apps/v1/namespaces/ws-anna/statefulsets", new AgentProxyPort.K8sApiResponse(200,
                "{\"items\":[{\"metadata\":{\"name\":\"shop-cassandra-dc1-default-sts\",\"labels\":{\"cassandra.datastax.com/cluster\":\"shop-cassandra\"}}}]}"));
        answer("/api/v1/namespaces/ws-anna/secrets/shop-cassandra-public-tls", new AgentProxyPort.K8sApiResponse(200, "{\"metadata\":{}}"));
        answer("/api/v1/namespaces/ws-anna/secrets/cassandra-server-keystore-secret", new AgentProxyPort.K8sApiResponse(200, "{\"metadata\":{}}"));
        when(agent.sendApiRequest(any(), eq("DELETE"), any(), any(), any())).thenReturn(new AgentProxyPort.K8sApiResponse(200, "{}"));

        var response = controller.deleteDisks(new DatabasePodController.DisksRequest(shared, "ws-anna", "shop", "CASSANDRA"), anna);
        assertThat(response.getBody().reachable()).isTrue();
        assertThat(response.getBody().names()).containsExactly("server-data-shop-0");

        verify(agent).sendApiRequest(eq(shared), eq("DELETE"), eq("/apis/cassandra.datastax.com/v1beta1/namespaces/ws-anna/cassandradatacenters/dc1"), any(), any());
        verify(agent).sendApiRequest(eq(shared), eq("DELETE"), eq("/apis/apps/v1/namespaces/ws-anna/statefulsets/shop-cassandra-dc1-default-sts"), any(), any());
        verify(agent).sendApiRequest(eq(shared), eq("DELETE"), eq("/api/v1/namespaces/ws-anna/secrets/shop-cassandra-public-tls"), any(), any());
        verify(agent).sendApiRequest(eq(shared), eq("DELETE"), eq("/api/v1/namespaces/ws-anna/secrets/cassandra-server-keystore-secret"), any(), any());
        verify(agent).sendApiRequest(eq(shared), eq("DELETE"), eq("/api/v1/namespaces/ws-anna/persistentvolumeclaims/server-data-shop-0"), any(), any());
    }

    @Test
    void aPermitIsGoodForOneDatabaseOnly() {
        DatabaseAccess access = new DatabaseAccess(clusters, workspaces);
        DatabaseBackupJobController backups = new DatabaseBackupJobController(access, mock(DatabaseJobService.class));
        assertThat(backups.permit(new DatabaseBackupJobController.Database(shared, "ws-anna", "shop-0"), ben).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        String permit = access.permit(shared, "ws-anna", "shop-0");
        String job = "a8s-backup-" + "a".repeat(32);
        assertThat(backups.status(job, shared, "ws-anna", "shop-0", permit).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(backups.status(job, shared, "ws-anna", "shop-0", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(backups.status(job, shared, "ws-anna", "other-0", permit).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(backups.status(job, shared, "ws-ben", "shop-0", permit).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(backups.status(job, annas, "ws-anna", "shop-0", permit).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(backups.stop("somebody-elses-job", shared, "ws-anna", "shop-0", permit).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(backups.start(new DatabaseBackupJobController.JobRequest(
                new DatabaseBackupJobController.Database(shared, "ws-anna", "shop-0"), job, true, "https://s"), "x").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void touchesNoPodThatIsNoDatabase() {
        assertThat(run(shared, "web-0", anna)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(run(shared, "missing-0", anna)).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(controller.getLogs(shared, "ws-anna", "web-0", 10, anna).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(controller.getLogs(shared, "ws-anna", "shop-0/../web-0", 10, anna).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        controller.restart(new DatabasePodController.PodRequest(shared, "ws-anna", "web-0"), anna);
        verify(agent, never()).sendApiRequest(any(), eq("DELETE"), any(), any(), any());
        verifyNoInteractions(commands);
    }

    @Test
    @SuppressWarnings("unchecked")
    void measuresOnlyDatabasesAndDoesNotInventNumbers() {
        List<Map<String, Object>> pods = (List<Map<String, Object>>) controller.getUsage(shared, "ws-anna", anna).getBody().get("pods");
        assertThat(pods).hasSize(1);
        assertThat(pods.getFirst()).containsEntry("name", "shop-0").containsEntry("ready", true).containsEntry("restarts", 2)
                .containsEntry("cpuLimit", 0.5).containsEntry("memoryLimit", 1073741824L)
                .containsEntry("cpuUsed", null).containsEntry("diskUsed", null);

        answer("/apis/metrics.k8s.io/v1beta1/namespaces/ws-anna/pods", new AgentProxyPort.K8sApiResponse(200,
                "{\"items\":[{\"metadata\":{\"name\":\"shop-0\"},\"containers\":[{\"usage\":{\"cpu\":\"100m\",\"memory\":\"256Mi\"}}]}]}"));
        answer("/api/v1/nodes/n1/proxy/stats/summary", new AgentProxyPort.K8sApiResponse(200, """
                {"pods":[{"podRef":{"name":"shop-0","namespace":"ws-other"},"volume":[{"pvcRef":{"name":"x"},"usedBytes":9,"capacityBytes":99}]},
                         {"podRef":{"name":"shop-0","namespace":"ws-anna"},"volume":[{"usedBytes":1,"capacityBytes":500},
                          {"pvcRef":{"name":"data-shop-0"},"usedBytes":30,"capacityBytes":100}]}]}"""));
        pods = (List<Map<String, Object>>) controller.getUsage(shared, "ws-anna", anna).getBody().get("pods");
        assertThat(pods.getFirst()).containsEntry("cpuUsed", 0.1).containsEntry("memoryUsed", 268435456L)
                .containsEntry("diskUsed", 30L).containsEntry("diskSize", 100L);
    }
}

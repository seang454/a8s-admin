package co.istad.dbaas.application.service.console;

import co.istad.dbaas.application.service.DatabaseCommandException;
import co.istad.dbaas.application.service.DatabasePodClient;
import co.istad.dbaas.application.service.DatabaseRuntimeService;
import co.istad.dbaas.application.service.console.DatabaseConsoleService.Caller;
import co.istad.dbaas.application.service.console.DatabaseConsoleService.Data;
import co.istad.dbaas.application.service.console.DatabaseConsoleService.QueryAnswer;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Ref;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The answers below are what the real programs wrote. */
class DatabaseConsoleServiceTest {

    private final ChangeDatabaseUseCase databases = mock(ChangeDatabaseUseCase.class);
    private final DatabaseRuntimeService runtime = mock(DatabaseRuntimeService.class);
    private final DatabasePodClient pods = mock(DatabasePodClient.class);
    private final DatabaseConsoleService console = new DatabaseConsoleService(databases, runtime, pods);

    private Caller caller(String engine, String output) {
        when(databases.currentPassword(Ref.single("id"))).thenReturn("it's");
        when(runtime.fetchPods("ws", "cluster", "Bearer t")).thenReturn(List.of(Map.of()));
        when(runtime.findPod(any(), any())).thenReturn(Map.of("name", "shop-0", "ready", true));
        when(pods.run(any(), any(), any(), any(), any(), any())).thenReturn(output);
        return new Caller("id", Map.of("engine", engine, "namespace", "ws", "targetClusterName", "cluster", "username", "shop_user",
                "databaseName", engine.equals("REDIS") ? "0" : "shop"), "Bearer t");
    }

    private String script() {
        ArgumentCaptor<String> script = ArgumentCaptor.forClass(String.class);
        verify(pods).run(any(), any(), any(), any(), script.capture(), any());
        return script.getValue();
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            row.put((String) pairs[i], pairs[i + 1]);
        }
        return row;
    }

    @Test
    void showsAPageOfAPostgresTable() {
        Data data = console.data(caller("POSTGRESQL", """
                attname,format_type
                id,integer
                a,text
                ?column?
                a8s-next-table
                id,a
                1,"x, ""y""
                z"
                2,\u2400a8s
                3,
                """), "public", "My Table", "4", 2);
        assertEquals(List.of(row("id", "1", "a", "x, \"y\"\nz"), row("id", "2", "a", null)), data.rows());
        assertEquals("integer", data.columns().getFirst().type());
        assertTrue(data.hasMore());
        assertEquals("6", data.nextCursor());
        assertTrue(script().contains("\"public\".\"My Table\" LIMIT 3 OFFSET 4"));
    }

    @Test
    void tellsPostgresRowsFromDoneWork() {
        QueryAnswer done = console.query(caller("POSTGRESQL", "INSERT 0 3\n"), "insert");
        assertFalse(done.resultSet());
        assertEquals(3, done.affectedRows());
        QueryAnswer none = console.query(caller("POSTGRESQL", "id,a\n"), "select");
        assertTrue(none.resultSet());
        assertEquals(2, none.columns().size());
        QueryAnswer twice = console.query(caller("POSTGRESQL", "a,a\n1,2\n"), "select 1 a, 2 a");
        assertEquals(List.of(row("a", "1", "a#2", "2")), twice.rows());
    }

    @Test
    void readsMySqlTablesAndCounts() {
        String rows = "<?xml version=\"1.0\"?>\n<resultset statement=\"EXECUTE a8s\" xmlns:xsi=\"x\">\n  <row>\n\t<field name=\"a\">&lt;b&gt; &amp;\nz</field>\n"
                + "\t<field name=\"b\" xsi:nil=\"true\" />\n  </row>\n</resultset>\n";
        String count = "<?xml version=\"1.0\"?>\n<resultset statement=\"x\">\n  <row>\n\t<field name=\"a8s_affected\">%d</field>\n  </row>\n</resultset>\n";
        assertEquals(List.of(row("a", "<b> &\nz", "b", null)), console.query(caller("MYSQL", rows + count.formatted(-1)), "select").rows());
        assertTrue(console.query(caller("MYSQL", count.formatted(-1)), "select").resultSet());
        assertEquals(4, console.query(caller("MYSQL", count.formatted(4)), "insert").affectedRows());
    }

    @Test
    void readsMongoDocumentsAndErrors() {
        Data data = console.data(caller("MONGODB", "[{\"_id\":{\"$oid\":\"6b34\"},\"n\":1},{\"_id\":7,\"sub\":{\"a\":[1]}}]"), null, "users", null, null);
        assertEquals(List.of(row("_id", "6b34", "n", 1, "sub", null), row("_id", 7, "n", null, "sub", "{\"a\":[1]}")), data.rows());
        assertFalse(data.hasMore());

        Caller caller = caller("MONGODB", "");
        when(pods.run(any(), any(), any(), any(), any(), any())).thenThrow(new DatabaseCommandException("{\n  \"message\": \"not \\\"allowed\\\"\",\n  \"stack\": \"…"));
        assertEquals("not \"allowed\"", assertThrows(DatabaseCommandException.class, () -> console.query(caller, "x")).getMessage());
    }

    @Test
    void readsRedisKeysAndErrors() {
        assertEquals(List.of("a key", "h"), console.objects(caller("REDIS", "[[\"h\",\"hash\"],[\"a key\",\"string\"]]"), "0").items().stream()
                .map(ConsoleEngine.Item::label).toList());
        assertEquals("(nil)", console.query(caller("REDIS", "null"), "GET x").message());
        assertEquals("ERR unknown", assertThrows(DatabaseCommandException.class,
                () -> console.query(caller("REDIS", "error:\"ERR unknown\""), "WRONG")).getMessage());
    }

    private static Map<String, Object> server(String name, boolean ready, String role) {
        return Map.of("name", name, "ready", ready, "labels", Map.of("cnpg.io/instanceRole", role));
    }

    private Caller clusterCaller(String engine, String output, Map<String, Object>... servers) {
        Ref ref = Ref.cluster("ws", "shop");
        when(databases.currentPassword(ref)).thenReturn("it's");
        when(runtime.fetchPods("ws", "cluster", "Bearer t")).thenReturn(List.of(Map.of()));
        when(runtime.findServers(any(), any())).thenReturn(List.of(servers));
        when(pods.run(any(), any(), any(), any(), any(), any())).thenReturn(output);
        return new Caller(ref, Map.of("engine", engine, "releaseName", "shop", "namespace", "ws", "targetClusterName", "cluster",
                "username", "admin", "databaseName", "shop"), "Bearer t");
    }

    private void ranOnlyIn(String pod, String container) {
        verify(pods).run(any(), any(), any(), any(), any(), any());
        verify(pods).run(any(), any(), eq(pod), eq(container), any(), any());
    }

    @Test
    void asksTheMainServerOfAPostgresCluster() {
        console.query(clusterCaller("POSTGRESQL", "INSERT 0 1\n", server("shop-postgresql-1", true, "replica"),
                server("shop-postgresql-2", true, "primary")), "insert");
        ranOnlyIn("shop-postgresql-2", "postgres");
        assertTrue(script().contains("-h 127.0.0.1 -U 'admin'"));
        assertTrue(script().contains("TMPDIR=/dev/shm"));
    }

    @Test
    void asksADatabaseServerAndNoProxy() {
        console.namespaces(clusterCaller("MYSQL", "", server("shop-mysql-haproxy-0", true, ""), server("shop-mysql-pxc-0", false, ""),
                server("shop-mysql-pxc-1", true, "")));
        ranOnlyIn("shop-mysql-pxc-1", "pxc");
        assertTrue(script().contains("CREATE DATABASE IF NOT EXISTS `shop`"));
    }

    @Test
    void letsTheMongoClientFindTheMainServer() {
        console.namespaces(clusterCaller("MONGODB", "shop", server("shop-mongodb-public-x", true, ""), server("shop-mongodb-rs0-0", true, "")));
        ranOnlyIn("shop-mongodb-rs0-0", "mongod");
        assertTrue(script().contains("/shop?replicaSet=rs0&authSource=admin"));
    }

    @Test
    void collectsTheKeysOfAllRedisServers() {
        Caller caller = clusterCaller("REDIS", "", server("shop-redis-follower-0", true, ""), server("shop-redis-leader-0", true, ""),
                server("shop-redis-leader-1", true, ""));
        when(pods.run(any(), any(), eq("shop-redis-leader-0"), eq("shop-redis-leader"), any(), any())).thenReturn("[[\"z\",\"hash\"]]");
        when(pods.run(any(), any(), eq("shop-redis-leader-1"), eq("shop-redis-leader"), any(), any())).thenReturn("[[\"a\",\"string\"]]");
        assertEquals(List.of("a", "z"), console.objects(caller, null).items().stream().map(ConsoleEngine.Item::label).toList());
        verify(pods, times(2)).run(any(), any(), any(), any(), any(), any());
        verify(pods, times(2)).run(any(), any(), any(), any(), org.mockito.ArgumentMatchers.contains("redis-cli -c -e --json --no-auth-warning --user 'admin' -n 0"), any());
    }

    @Test
    void hidesThatRedisWentOnToAnotherServer() {
        String moved = "-> Redirected to slot [15419] located at 10.42.0.17:6379\n";
        Map<String, Object> leader = server("shop-redis-leader-0", true, "");
        assertEquals("1", console.query(clusterCaller("REDIS", moved + "1", leader), "HSET a b c").message());
        assertEquals(2, console.query(clusterCaller("REDIS", moved + "[\"x\",\"y\"]", leader), "LRANGE a 0 9").rows().size());
        assertEquals("ERR wrong", assertThrows(DatabaseCommandException.class,
                () -> console.query(clusterCaller("REDIS", moved + "error:\"ERR wrong\"", leader), "X a")).getMessage());
    }

    @Test
    void needsAServerOfTheClusterThatRuns() {
        assertThrows(DatabaseCommandException.class, () -> console.namespaces(
                clusterCaller("POSTGRESQL", "", server("shop-postgresql-1", true, "replica"))));
        assertThrows(IllegalArgumentException.class, () -> console.namespaces(clusterCaller("CASSANDRA", "")));
        verify(pods, never()).run(any(), any(), any(), any(), any(), any());
    }

    @Test
    void neverRunsACommandOfTheClient() {
        assertThrows(IllegalArgumentException.class, () -> console.query(caller("POSTGRESQL", ""), " \\\\! id"));
        assertThrows(IllegalArgumentException.class, () -> console.query(caller("REDIS", ""), "GET a\nGET b"));
        verify(pods, never()).run(any(), any(), any(), any(), any(), any());
        console.query(caller("MYSQL", ""), "system id");
        assertFalse(script().contains("system id"));
    }

    @Test
    void cannotLeaveTheQuotes() {
        console.query(caller("POSTGRESQL", "x\n"), "select '; rm -rf /'");
        assertTrue(script().contains("-c 'select '\\''; rm -rf /'\\'''"));
        assertTrue(script().contains("PGPASSWORD='it'\\''s'"));
    }

    @Test
    void needsARunningDatabaseItKnows() {
        Caller stopped = caller("MYSQL", "");
        when(runtime.findPod(any(), any())).thenReturn(Map.of("name", "shop-0", "ready", false));
        assertThrows(DatabaseCommandException.class, () -> console.namespaces(stopped));
        assertFalse(console.test(stopped).success());
        assertThrows(IllegalArgumentException.class, () -> console.namespaces(caller("ORACLE", "")));
        assertThrows(IllegalArgumentException.class, () -> console.query(caller("MYSQL", ""), "x".repeat(60_000)));
        verify(pods, never()).run(any(), any(), any(), any(), any(), any());
    }
}

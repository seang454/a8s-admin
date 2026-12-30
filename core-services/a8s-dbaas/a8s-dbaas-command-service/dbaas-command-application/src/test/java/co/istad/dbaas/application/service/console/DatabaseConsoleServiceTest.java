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

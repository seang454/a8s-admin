package co.istad.dbaas.application.service.console;

import co.istad.dbaas.application.service.DatabaseCommandException;
import co.istad.dbaas.application.service.DatabasePodClient;
import co.istad.dbaas.application.service.DatabaseRuntimeService;
import co.istad.dbaas.application.service.console.ConsoleEngine.Answer;
import co.istad.dbaas.application.service.console.ConsoleEngine.Item;
import co.istad.dbaas.application.service.console.ConsoleEngine.Login;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Ref;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Lets people look into their database. Everything runs in the pod of the database and with the rights of its own user,
 * so no port has to be opened and nobody can do more than from outside.
 */
@Service
@RequiredArgsConstructor
public class DatabaseConsoleService {

    private static final Map<String, ConsoleEngine> ENGINES = Map.of("POSTGRESQL", new PostgresConsole(), "MYSQL", new MySqlConsole(),
            "MONGODB", new MongoConsole(), "REDIS", new RedisConsole());
    private static final int MAX_PAGE = 200;
    private static final int MAX_ROWS = 1000;
    private static final int MAX_STATEMENT = 50_000;
    /** Linux takes at most 128 KB for one argument of a program. */
    private static final int MAX_SCRIPT = 120_000;

    private final ChangeDatabaseUseCase databases;
    private final DatabaseRuntimeService runtime;
    private final DatabasePodClient pods;

    public record Test(String engine, boolean success, String message, String serverVersion) {}

    public record Items(String engine, String namespace, String scopeLabel, List<Item> items) {}

    public record Data(String engine, String namespace, String objectName, List<Grid.Column> columns, List<Map<String, Object>> rows,
                       String cursor, String nextCursor, boolean hasMore, int pageSize, String message) {}

    public record QueryAnswer(String engine, boolean resultSet, List<Grid.Column> columns, List<Map<String, Object>> rows,
                              Integer affectedRows, String message) {}

    /** @param database what is saved of it */
    public record Caller(Ref ref, Map<String, Object> database, String authHeader) {
        public Caller(String id, Map<String, Object> database, String authHeader) {
            this(Ref.single(id), database, authHeader);
        }

        private boolean isCluster() {
            return ref.clusterId() != null;
        }

        private String text(String key) {
            return database.get(key) == null ? "" : database.get(key).toString();
        }

        private String engine() {
            return text("engine").toLowerCase(Locale.ROOT);
        }
    }

    public Test test(Caller caller) {
        ConsoleEngine engine = engineOf(caller);
        try {
            String version = engine.readVersion(run(caller, engine, engine.version(loginOf(caller))));
            return new Test(caller.engine(), true, "The database answers.", version);
        } catch (DatabaseCommandException ex) {
            return new Test(caller.engine(), false, ex.getMessage(), null);
        }
    }

    public Items namespaces(Caller caller) {
        ConsoleEngine engine = engineOf(caller);
        Login login = loginOf(caller);
        return new Items(caller.engine(), null, engine.namespacesLabel(), engine.readNamespaces(login, run(caller, engine, engine.namespaces(login))));
    }

    public Items objects(Caller caller, String namespace) {
        ConsoleEngine engine = engineOf(caller);
        String scope = namespace == null || namespace.isBlank() ? defaultNamespace(caller) : namespace;
        String script = engine.objects(loginOf(caller), scope);
        List<Map<String, Object>> servers = serversOf(caller, engine);
        List<Item> found = (engine.isDataSpread() ? servers : servers.subList(0, 1)).stream()
                .flatMap(server -> engine.readObjects(scope, run(caller, engine, server, script)).stream()).toList();
        return new Items(caller.engine(), scope, engine.objectsLabel(), caller.isCluster() && engine.isDataSpread()
                ? found.stream().sorted(Comparator.comparing(Item::label)).limit(MAX_ROWS).toList() : found);
    }

    public Data data(Caller caller, String namespace, String object, String cursor, Integer pageSize) {
        ConsoleEngine engine = engineOf(caller);
        String scope = namespace == null || namespace.isBlank() ? defaultNamespace(caller) : namespace;
        int size = pageSize == null ? 50 : Math.clamp(pageSize, 1, MAX_PAGE);
        int offset = cursor != null && cursor.matches("\\d{1,9}") ? Integer.parseInt(cursor) : 0;
        Grid found = engine.readData(run(caller, engine, engine.data(loginOf(caller), scope, object, offset, size + 1)));
        boolean more = found.rows().size() > size;
        Grid page = found.firstRows(size);
        return new Data(caller.engine(), scope, object, page.columns(), page.rows(), offset == 0 ? null : String.valueOf(offset),
                more ? String.valueOf(offset + size) : null, more, size, null);
    }

    public QueryAnswer query(Caller caller, String statement) {
        if (statement == null || statement.isBlank()) {
            throw new IllegalArgumentException("Write a query first.");
        }
        if (statement.length() > MAX_STATEMENT) {
            throw new IllegalArgumentException("This query is too long.");
        }
        ConsoleEngine engine = engineOf(caller);
        Answer answer = engine.readAnswer(run(caller, engine, engine.query(loginOf(caller), statement)));
        if (answer.grid() == null) {
            return new QueryAnswer(caller.engine(), false, List.of(), List.of(), answer.affectedRows(), answer.message());
        }
        boolean cut = answer.grid().rows().size() > MAX_ROWS;
        Grid shown = answer.grid().firstRows(MAX_ROWS);
        return new QueryAnswer(caller.engine(), true, shown.columns(), shown.rows(), answer.affectedRows(),
                cut ? "Only the first " + MAX_ROWS + " rows are shown." : answer.message());
    }

    private static String defaultNamespace(Caller caller) {
        return caller.text("engine").equals("POSTGRESQL") ? "public" : databaseName(caller);
    }

    private static String databaseName(Caller caller) {
        // a Redis cluster has only this one
        return caller.isCluster() && caller.text("engine").equals("REDIS") ? "0" : caller.text("databaseName");
    }

    private static ConsoleEngine engineOf(Caller caller) {
        ConsoleEngine engine = ENGINES.get(caller.text("engine"));
        if (engine == null) {
            throw new IllegalArgumentException("A8S cannot open this type of database yet.");
        }
        return engine;
    }

    private Login loginOf(Caller caller) {
        try {
            return new Login(caller.text("username"), databases.currentPassword(caller.ref()), databaseName(caller), caller.isCluster());
        } catch (IllegalStateException ex) {
            // GitHub, where the password is kept, did not answer
            throw new DatabaseCommandException("A8S cannot read the login of this database right now. Please try again.");
        }
    }

    private String run(Caller caller, ConsoleEngine engine, String script) {
        return run(caller, engine, serversOf(caller, engine).getFirst(), script);
    }

    /** Never empty. A single database has one; of a cluster, those that can answer. */
    private List<Map<String, Object>> serversOf(Caller caller, ConsoleEngine engine) {
        List<Map<String, Object>> found = runtime.fetchPods(caller.text("namespace"), caller.text("targetClusterName"), caller.authHeader());
        List<Map<String, Object>> servers = List.of();
        if (found != null && caller.isCluster()) {
            servers = runtime.findServers(caller.database(), found).stream().filter(engine::isClusterServer).toList();
        } else if (found != null) {
            servers = Stream.ofNullable(runtime.findPod(caller.database(), found)).toList();
        }
        servers = servers.stream().filter(pod -> Boolean.TRUE.equals(pod.get("ready"))).toList();
        if (servers.isEmpty()) {
            throw new DatabaseCommandException("The database must be running to look into it.");
        }
        return servers;
    }

    private String run(Caller caller, ConsoleEngine engine, Map<String, Object> pod, String script) {
        if (script.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_SCRIPT) {
            throw new IllegalArgumentException("This query is too long.");
        }
        String container = caller.isCluster() ? engine.clusterContainer(caller.text("releaseName")) : engine.container();
        try {
            return pods.run(caller.text("targetClusterName"), caller.text("namespace"), String.valueOf(pod.get("name")), container,
                    script, caller.authHeader());
        } catch (DatabaseCommandException ex) {
            throw new DatabaseCommandException(engine.readError(ex.getMessage()));
        }
    }
}

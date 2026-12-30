package co.istad.dbaas.service;

import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase.Placement;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort;
import co.istad.dbaas.service.port.output.GitOpsRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ByteArrayResource;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class GitOpsDbClusterServiceImplTest {

    private static final String CLUSTER = "cluster-87c87dd4-e2c3-4ebd-8905-d9367df4c34a";
    private static final String NAMESPACE = "ws-seang-da9e24";

    /** Stands in for GitHub: repository URL + path -> content. */
    private final Map<String, String> files = new HashMap<>();
    private boolean gitHubIsDown;
    private InMemoryRegistry registry;
    private GitOpsDbClusterServiceImpl service;

    @BeforeEach
    void setUp() {
        registry = new InMemoryRegistry();
        service = newService();
    }

    private GitOpsDbClusterServiceImpl newService() {
        return new GitOpsDbClusterServiceImpl(new FakeRepository(), registry);
    }

    /** MySQL cannot start with a backslash in it. */
    private static String passwordFor(String engine) {
        return engine.equals("MYSQL") ? "Pa\"ssword1" : "Pa\"ss\\word1";
    }

    private static Map<String, Object> singlePayload(String engine) {
        Map<String, Object> database = new HashMap<>(Map.of(
                "engine", engine, "version", "8.0", "storageSize", "20Gi", "databaseName", "shop",
                "username", "shop_user", "password", passwordFor(engine), "profile", "MEDIUM_2C_4G"));
        return new HashMap<>(Map.of("deploymentId", "id-" + engine, "releaseName", "shop-" + engine.toLowerCase(),
                "targetClusterName", CLUSTER, "database", database));
    }

    private static Map<String, Object> clusterPayload(String engine) {
        String secret = switch (engine) {
            case "MYSQL" -> "mysqlPassword";
            case "MONGODB" -> "mongoPassword";
            case "REDIS" -> "redisPassword";
            case "CASSANDRA" -> "cassandraPassword";
            default -> "pgPassword";
        };
        return new HashMap<>(Map.of(
                "releaseName", "ha-" + engine.toLowerCase(),
                "cluster", Map.of("name", "HA " + engine, "platformConfig", Map.of("targetClusterName", CLUSTER)),
                "database", new HashMap<>(Map.of("engine", engine, "databaseName", "shop", "username", "shop_user",
                        "storageSize", "20Gi", "mysql", Map.of("haproxySize", 3),
                        "backup", Map.of("enabled", true, "schedule", "30 1 * * *"))),
                "secrets", Map.of(secret, "S3cret-value")));
    }

    private Properties committed(Map<String, Object> record) throws Exception {
        String yaml = files.get(record.get("gitopsRepo") + "|" + record.get("gitopsPath"));
        assertNotNull(yaml);
        // Kept so the charts in a8s-blueprints can be rendered with exactly these values.
        Path out = Path.of("build", "rendered-values", record.get("releaseName") + ".yaml");
        Files.createDirectories(out.getParent());
        Files.writeString(out, yaml);
        Files.writeString(out.resolveSibling(record.get("releaseName") + ".app.yaml"),
                files.get(record.get("gitopsRepo") + "|" + record.get("applicationPath")));

        YamlPropertiesFactoryBean parser = new YamlPropertiesFactoryBean();
        parser.setResources(new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));
        return parser.getObject();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MYSQL", "MONGODB", "REDIS", "CASSANDRA", "SQLSERVER"})
    void singleDatabaseKeepsWhatTheUserChose(String engine) throws Exception {
        Properties values = committed(service.deploySingleDatabase(NAMESPACE, singlePayload(engine)));

        assertEquals("shop_user", values.getProperty("auth.username"));
        assertEquals(passwordFor(engine), values.getProperty("auth.password"));
        assertEquals("20Gi", values.getProperty("persistence.size"));
        assertEquals("4Gi", values.getProperty("resources.limits.memory"));
        boolean needsAdministrator = List.of("MYSQL", "MONGODB", "CASSANDRA", "SQLSERVER").contains(engine);
        assertEquals(needsAdministrator, values.getProperty("auth.rootPassword") != null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MYSQL", "MONGODB", "REDIS", "CASSANDRA"})
    void clusterGetsThePasswordTheUserChose(String engine) throws Exception {
        Properties values = committed(service.deployClusterDatabase(NAMESPACE, clusterPayload(engine)));

        String key = switch (engine) {
            case "MYSQL" -> "mysql.credentials.rootPassword";
            case "MONGODB" -> "mongodb.credentials.databaseAdminPassword";
            case "REDIS" -> "redis.auth.password";
            case "CASSANDRA" -> "cassandra.credentials.password";
            default -> "postgresql.credentials.admin";
        };
        assertEquals("S3cret-value", values.getProperty(key));
        assertEquals("false", values.getProperty("traefikTcpGateway.enabled"));
        assertEquals("false", values.getProperty("publicAccess.enabled"));
        values.stringPropertyNames().stream()
                .filter(name -> name.toLowerCase().contains("password") || name.contains("credentials"))
                .forEach(name -> assertFalse(values.getProperty(name).isBlank(), name + " is empty"));
    }

    private static Map<String, Object> publicPayload(String engine, String username, String password) {
        Map<String, Object> payload = singlePayload(engine);
        payload.put("externalAccess", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> database = (Map<String, Object>) payload.get("database");
        database.put("username", username);
        database.put("password", password);
        return payload;
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MONGODB", "REDIS"})
    void aDatabaseIsPublicOnlyWhenAskedFor(String engine) throws Exception {
        Map<String, Object> privateOne = service.deploySingleDatabase(NAMESPACE, singlePayload(engine));
        assertNull(committed(privateOne).getProperty("externalAccess.enabled"));
        assertNull(privateOne.get("externalHost"));

        registry = new InMemoryRegistry();
        service = newService();
        Map<String, Object> publicOne = service.deploySingleDatabase(NAMESPACE, publicPayload(engine, "shop_user", "Long-Enough-2026"));
        String host = "shop-" + engine.toLowerCase() + "-db-" + NAMESPACE + ".c-87c87dd4.seang.shop";
        assertEquals("true", committed(publicOne).getProperty("externalAccess.enabled"));
        assertEquals(host, committed(publicOne).getProperty("externalAccess.host"));
        Map<String, Object> known = service.findSingleDatabase("id-" + engine).orElseThrow();
        assertEquals(host, known.get("externalHost"));
        assertEquals(443, known.get("externalPort"));
        assertFalse(known.toString().contains("Long-Enough-2026"));
    }

    private void refuses(String engine, String databaseName, String username, String password) {
        Map<String, Object> payload = singlePayload(engine);
        @SuppressWarnings("unchecked")
        Map<String, Object> database = (Map<String, Object>) payload.get("database");
        database.putAll(Map.of("databaseName", databaseName, "username", username, "password", password));
        assertThrows(IllegalArgumentException.class, () -> service.deploySingleDatabase(NAMESPACE, payload),
                engine + " " + databaseName + " " + username + " " + password);
    }

    @Test
    void sqlServerAndOracleGetOnlyWhatTheyAccept() throws Exception {
        refuses("SQLSERVER", "shop", "shop_user", "onlylowercase");
        refuses("SQLSERVER", "shop", "shop_user", "Shop_User12345");
        refuses("SQLSERVER", "shop", "sa", "Long-Enough-2026");
        refuses("SQLSERVER", "master", "shop_user", "Long-Enough-2026");
        refuses("SQLSERVER", "x]; drop database y", "shop_user", "Long-Enough-2026");
        refuses("ORACLE", "FREEPDB1", "shop_user", "Long-Enough-2026");
        refuses("ORACLE", "shop", "system", "Long-Enough-2026");
        refuses("ORACLE", "shop", "shop_user", "has\"quote-2026");
        assertTrue(files.isEmpty());

        Map<String, Object> payload = singlePayload("ORACLE");
        @SuppressWarnings("unchecked")
        Map<String, Object> database = (Map<String, Object>) payload.get("database");
        database.put("password", "Long-Enough-2026");
        Map<String, Object> record = service.deploySingleDatabase(NAMESPACE, payload);
        assertEquals("a8s-oracle", record.get("chartName"));
        assertEquals(1521, record.get("servicePort"));
        assertNotNull(committed(record).getProperty("auth.rootPassword"));
        assertEquals(1433, service.deploySingleDatabase(NAMESPACE, singlePayload("SQLSERVER")).get("servicePort"));

        assertThrows(IllegalArgumentException.class, () -> service.deployClusterDatabase(NAMESPACE, clusterPayload("ORACLE")));
    }

    @ParameterizedTest
    @CsvSource({"ORACLE,SMALL_1C_2G,3Gi", "ORACLE,DEV_SHARED,3Gi", "ORACLE,MEDIUM_2C_4G,4Gi",
            "SQLSERVER,SMALL_1C_2G,2Gi", "SQLSERVER,DEV_SHARED,2Gi", "POSTGRESQL,SMALL_1C_2G,2Gi"})
    void theSmallestSizeIsEnoughToStart(String engine, String profile, String memory) throws Exception {
        Map<String, Object> payload = singlePayload(engine);
        @SuppressWarnings("unchecked")
        Map<String, Object> database = (Map<String, Object>) payload.get("database");
        database.putAll(Map.of("profile", profile, "password", "Long-Enough-2026"));

        assertEquals(memory, committed(service.deploySingleDatabase(NAMESPACE, payload)).getProperty("resources.limits.memory"));
    }

    @Test
    void everyClusterCanBePublic() throws Exception {
        Map<String, Object> payload = clusterPayload("POSTGRESQL");
        payload.put("externalAccess", true);
        payload.put("secrets", Map.of("pgPassword", "Long-Enough-2026"));
        @SuppressWarnings("unchecked")
        Map<String, Object> database = (Map<String, Object>) payload.get("database");
        database.put("publicHostnames", List.of("someone-elses-app.seang.shop"));

        Map<String, Object> record = service.deployClusterDatabase(NAMESPACE, payload);
        Properties values = committed(record);
        String host = "ha-postgresql-cluster-" + NAMESPACE + ".c-87c87dd4.seang.shop";
        assertEquals("true", values.getProperty("publicAccess.enabled"));
        assertEquals(host, values.getProperty("publicAccess.host"));
        assertEquals(List.of(host), record.get("publicHostnames"));
        assertEquals(443, record.get("publicPort"));
        assertEquals("shop_user", record.get("username"));

        Map<String, Integer> ports = new LinkedHashMap<>();
        for (String engine : List.of("MYSQL", "MONGODB", "REDIS", "CASSANDRA")) {
            Map<String, Object> other = clusterPayload(engine);
            other.put("externalAccess", true);
            other.put("secrets", Map.of(engine.toLowerCase().replace("mongodb", "mongo") + "Password", "Long-Enough-2026"));
            Map<String, Object> created = service.deployClusterDatabase(NAMESPACE, other);
            ports.put(engine, (Integer) created.get("publicPort"));
            assertEquals(String.valueOf(created.get("publicPort")), committed(created).getProperty("publicAccess.port"));
        }
        assertEquals(Map.of("MYSQL", 31000, "MONGODB", 443, "REDIS", 443, "CASSANDRA", 31001), ports);
        Map<String, Object> weak = clusterPayload("POSTGRESQL");
        weak.put("releaseName", "weak");
        weak.put("externalAccess", true);
        weak.put("secrets", Map.of("pgPassword", "short"));
        assertThrows(IllegalArgumentException.class, () -> service.deployClusterDatabase(NAMESPACE, weak));
    }

    @Test
    void aPublicDatabaseNeedsAStrongPassword() {
        for (String weak : List.of("Short1A", "alllowercase123", "NoNumbersInHere", "Shop_User12345")) {
            assertThrows(IllegalArgumentException.class,
                    () -> service.deploySingleDatabase(NAMESPACE, publicPayload("POSTGRESQL", "shop_user", weak)), weak);
        }
        assertThrows(IllegalArgumentException.class,
                () -> service.deploySingleDatabase(NAMESPACE, publicPayload("REDIS", "x on nopass", "Long-Enough-2026")));
        Map<String, Object> tooLong = publicPayload("POSTGRESQL", "shop_user", "Long-Enough-2026");
        tooLong.put("releaseName", "a".repeat(50));
        assertThrows(IllegalArgumentException.class, () -> service.deploySingleDatabase(NAMESPACE, tooLong));
        assertTrue(files.isEmpty());
    }

    private Map<String, Object> publicOne(String engine, String name) {
        Map<String, Object> payload = publicPayload(engine, "shop_user", "Long-Enough-2026");
        payload.put("releaseName", name);
        payload.put("deploymentId", "id-" + name);
        return payload;
    }

    @Test
    void whatCannotShareThePortOfTheWebsitesGetsItsOwn() throws Exception {
        assertEquals(443, service.deploySingleDatabase(NAMESPACE, publicOne("REDIS", "cache")).get("externalPort"));
        Map<String, Object> first = service.deploySingleDatabase(NAMESPACE, publicOne("MYSQL", "one"));
        assertEquals(31000, first.get("externalPort"));
        assertEquals("31000", committed(first).getProperty("externalAccess.port"));
        assertEquals(31001, service.deploySingleDatabase("ws-someone-else", publicOne("SQLSERVER", "two")).get("externalPort"));
        assertEquals(31002, service.deploySingleDatabase(NAMESPACE, publicOne("CASSANDRA", "three")).get("externalPort"));
        // Redis shares port 443, and the other three belong to two workspaces
        assertEquals(98, service.findPublicPorts(CLUSTER).free());

        // another cluster has its own ports, and a deleted database gives its port back
        Map<String, Object> elsewhere = publicOne("ORACLE", "four");
        elsewhere.put("targetClusterName", "cluster-11111111-2222-3333-4444-555555555555");
        assertEquals(31000, service.deploySingleDatabase(NAMESPACE, elsewhere).get("externalPort"));
        service.deleteDatabaseDeployment("id-two", "ws-someone-else", "two", "SQLSERVER", null);
        assertEquals(31001, service.deploySingleDatabase(NAMESPACE, publicOne("ORACLE", "five")).get("externalPort"));
    }

    @Test
    void aFailedCreationDoesNotKeepItsPort() {
        gitHubIsDown = true;
        assertThrows(IllegalStateException.class, () -> service.deploySingleDatabase(NAMESPACE, publicOne("MYSQL", "one")));
        gitHubIsDown = false;
        assertEquals(31000, service.deploySingleDatabase(NAMESPACE, publicOne("MYSQL", "one")).get("externalPort"));
    }

    @Test
    void publicDatabasesStopWhenAllPortsAreTaken() {
        for (int i = 0; i <= 100; i++) {
            service.deploySingleDatabase(NAMESPACE, publicOne("MYSQL", "db" + i));
        }
        assertEquals(0, service.findPublicPorts(CLUSTER).free());
        assertThrows(IllegalArgumentException.class, () -> service.deploySingleDatabase(NAMESPACE, publicOne("MYSQL", "toomany")));
        assertEquals(443, service.deploySingleDatabase(NAMESPACE, publicOne("MONGODB", "docs")).get("externalPort"));
    }

    @Test
    void theApplicationIsPlacedWhereTheClustersAgentLooks() {
        Map<String, Object> single = service.deploySingleDatabase(NAMESPACE, singlePayload("MYSQL"));
        Map<String, Object> cluster = service.deployClusterDatabase(NAMESPACE, clusterPayload("MYSQL"));

        Map<String, Object> app = application(single);
        Map<String, Object> metadata = child(app, "metadata");
        assertEquals("Application", app.get("kind"));
        assertEquals(CLUSTER, metadata.get("namespace"));
        assertTrue(metadata.get("name").toString().matches("ws-seang-da9e24-shop-mysql-[0-9a-f]{8}"));
        Map<String, Object> spec = child(app, "spec");
        assertEquals(Map.of("name", CLUSTER, "namespace", NAMESPACE), spec.get("destination"));
        List<?> sources = (List<?>) spec.get("sources");
        assertEquals(Map.of("repoURL", "single-repo", "targetRevision", "master", "ref", "uservalues"), sources.get(0));
        Map<?, ?> chart = (Map<?, ?>) sources.get(1);
        assertEquals("databases/single-database/a8s-mysql", chart.get("path"));
        assertEquals(Map.of("releaseName", "shop-mysql", "valueFiles",
                List.of("$uservalues/db-single/default/values.yaml", "$uservalues/" + single.get("gitopsPath"))), chart.get("helm"));

        assertTrue(single.get("applicationPath").toString().startsWith("apps/databases/" + CLUSTER + "/"));
        assertNotEquals(metadata.get("name"), child(application(cluster), "metadata").get("name"));
    }

    @Test
    void equalNamesInDifferentWorkspacesDoNotCollide() {
        Object mine = child(application(service.deploySingleDatabase(NAMESPACE, singlePayload("REDIS"))), "metadata").get("name");
        Object theirs = child(application(service.deploySingleDatabase("ws-someone-else", singlePayload("REDIS"))), "metadata").get("name");
        Object longName = child(application(service.deploySingleDatabase("ws-" + "x".repeat(55), singlePayload("REDIS"))), "metadata").get("name");

        assertNotEquals(mine, theirs);
        assertTrue(longName.toString().length() <= 53);
    }

    private Map<String, Object> application(Map<String, Object> record) {
        return new Yaml().load(files.get(record.get("gitopsRepo") + "|" + record.get("applicationPath")));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> child(Map<String, Object> parent, String key) {
        return (Map<String, Object>) parent.get(key);
    }

    @Test
    void userInputCannotAddKeysToTheFile() throws Exception {
        Map<String, Object> payload = singlePayload("POSTGRESQL");
        @SuppressWarnings("unchecked")
        Map<String, Object> database = (Map<String, Object>) payload.get("database");
        database.put("databaseName", "x\"\nimage:\n  repository: \"evil");

        Properties values = committed(service.deploySingleDatabase(NAMESPACE, payload));

        assertNull(values.getProperty("image.repository"));
        assertThrows(IllegalArgumentException.class, () -> {
            payload.put("targetClusterName", "../../apps");
            service.deploySingleDatabase(NAMESPACE, payload);
        });
    }

    @Test
    void databasesCanStillBeDeletedAfterARestart() {
        service.deploySingleDatabase(NAMESPACE, singlePayload("MYSQL"));
        service.deployClusterDatabase(NAMESPACE, clusterPayload("POSTGRESQL"));
        assertEquals(4, files.size());

        service = newService();

        assertEquals(1, service.listClusters(NAMESPACE).size());
        assertEquals(true, service.deleteDatabaseDeployment("id-MYSQL", "wrong-namespace", "x", "MYSQL", null).get("gitopsDeleted"));
        assertTrue(service.deleteClusterDatabase(NAMESPACE, "ha-postgresql", null).isPresent());
        assertTrue(files.isEmpty());
        assertTrue(service.listClusters(NAMESPACE).isEmpty());
    }

    @Test
    void databasesDeployedBeforeTheRegistryAreFoundInTheRepository() {
        String mine = "single-repo|db-single/clusters/" + CLUSTER + "/" + NAMESPACE + "/a8s-postgresql/mydb/values.yaml";
        String theirs = "single-repo|db-single/clusters/" + CLUSTER + "/ws-someone-else/a8s-postgresql/mydb/values.yaml";
        files.put(mine, "old");
        files.put(theirs, "old");

        assertEquals(true, service.deleteDatabaseDeployment("old-id", NAMESPACE, "mydb", "POSTGRESQL", null).get("gitopsDeleted"));

        assertFalse(files.containsKey(mine));
        assertTrue(files.containsKey(theirs));
        assertEquals(false, service.deleteDatabaseDeployment("old-id", NAMESPACE, "mydb", "POSTGRESQL", null).get("gitopsDeleted"));
    }

    @Test
    void tellsWhereADatabaseIsBeforeAndAfter() {
        Map<String, Object> payload = singlePayload("REDIS");
        Placement place = new Placement(CLUSTER, NAMESPACE, "shop-redis", null);
        assertEquals(Optional.of(place), service.findPlacement(false, NAMESPACE, payload));
        assertEquals("REDIS", service.findPlacement(true, NAMESPACE, payload).orElseThrow().clusterEngine());
        service.deploySingleDatabase(NAMESPACE, payload);
        assertEquals(Optional.empty(), service.findPlacement(false, NAMESPACE, payload));
        assertEquals(place, service.deleteDatabaseDeployment("id-REDIS", NAMESPACE, "shop-redis", "REDIS", null).get("placement"));
    }

    @Test
    void aSecondCassandraClusterWouldTakeOverTheFirst() {
        service.deployClusterDatabase(NAMESPACE, clusterPayload("CASSANDRA"));
        Map<String, Object> second = clusterPayload("CASSANDRA");
        second.put("releaseName", "other");
        assertThrows(IllegalArgumentException.class, () -> service.deployClusterDatabase(NAMESPACE, second));
        service.deployClusterDatabase("ws-someone-else", second);
        service.deleteClusterDatabase(NAMESPACE, "ha-cassandra", null);
        service.deployClusterDatabase(NAMESPACE, second);
    }

    @Test
    void aFailedDeleteCanBeRetried() {
        service.deploySingleDatabase(NAMESPACE, singlePayload("REDIS"));

        gitHubIsDown = true;
        assertThrows(IllegalStateException.class,
                () -> service.deleteDatabaseDeployment("id-REDIS", NAMESPACE, "shop-redis", "REDIS", null));

        gitHubIsDown = false;
        service.deleteDatabaseDeployment("id-REDIS", NAMESPACE, "shop-redis", "REDIS", null);
        assertTrue(files.isEmpty());
    }

    @Test
    void anExistingDatabaseIsNotOverwritten() {
        service.deploySingleDatabase(NAMESPACE, singlePayload("POSTGRESQL"));
        Map<String, String> before = Map.copyOf(files);

        assertThrows(DatabaseAlreadyExistsException.class,
                () -> service.deploySingleDatabase(NAMESPACE, singlePayload("POSTGRESQL")));

        assertEquals(before, files);
        service.deploySingleDatabase("ws-someone-else", singlePayload("POSTGRESQL"));
        assertEquals(4, files.size());
    }

    @Test
    void credentialsAreNeverStoredInTheRegistry() {
        service.deploySingleDatabase(NAMESPACE, singlePayload("MYSQL"));
        service.deployClusterDatabase(NAMESPACE, clusterPayload("MONGODB"));

        assertFalse(registry.entries.toString().contains("S3cret-value"));
        assertFalse(registry.entries.toString().contains("word1"));
    }

    private final class FakeRepository implements GitOpsRepositoryPort {
        @Override public String commitChanges(String repo, Map<String, String> changes, String message) {
            if (gitHubIsDown) throw new IllegalStateException("GitHub is down");
            changes.forEach((path, content) -> {
                if (content == null) files.remove(repo + "|" + path);
                else files.put(repo + "|" + path, content);
            });
            return "abcdef1234";
        }
        @Override public String readFile(String repo, String path) { return files.get(repo + "|" + path); }
        @Override public List<String> listFiles(String repo) {
            return files.keySet().stream().filter(key -> key.startsWith(repo + "|")).map(key -> key.substring(repo.length() + 1)).toList();
        }
        @Override public String getRepoUrl() { return "ha-repo"; }
        @Override public String getSingleDbRepoUrl() { return "single-repo"; }
        @Override public String getDefaultRevision() { return "master"; }
        @Override public String getBlueprintsRepoUrl() { return "blueprints"; }
        @Override public String getHaDbChartPath() { return "databases/ha-cluster-database/db-cluster"; }
        @Override public String getSingleDbChartRoot() { return "databases/single-database"; }
    }

    private static final class InMemoryRegistry implements GitOpsDeploymentRegistryPort {
        private final List<Entry> entries = new ArrayList<>();

        @Override public void save(Entry entry) { entries.add(entry); }
        @Override public Optional<Entry> findByDeploymentId(String id) {
            return entries.stream().filter(entry -> id.equals(entry.deploymentId())).findFirst();
        }
        @Override public List<Entry> findAll(Kind kind, String namespace) {
            return entries.stream().filter(e -> e.kind() == kind && e.namespace().equals(namespace)).toList();
        }
        @Override public List<Entry> findAllOnCluster(String targetClusterName) {
            return entries.stream().filter(e -> e.targetClusterName().equals(targetClusterName)).toList();
        }
        @Override public void delete(Entry entry) { entries.remove(entry); }
    }
}

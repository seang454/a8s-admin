package co.istad.dbaas.service;

import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort;
import co.istad.dbaas.service.port.output.GitOpsRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ByteArrayResource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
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

    private static Map<String, Object> singlePayload(String engine) {
        Map<String, Object> database = new HashMap<>(Map.of(
                "engine", engine, "version", "8.0", "storageSize", "20Gi", "databaseName", "shop",
                "username", "shop_user", "password", "Pa\"ss\\word1", "profile", "MEDIUM_2C_4G"));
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

        YamlPropertiesFactoryBean parser = new YamlPropertiesFactoryBean();
        parser.setResources(new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));
        return parser.getObject();
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MYSQL", "MONGODB", "REDIS", "CASSANDRA"})
    void singleDatabaseKeepsWhatTheUserChose(String engine) throws Exception {
        Properties values = committed(service.deploySingleDatabase(NAMESPACE, singlePayload(engine)));

        assertEquals("shop_user", values.getProperty("auth.username"));
        assertEquals("Pa\"ss\\word1", values.getProperty("auth.password"));
        assertEquals("20Gi", values.getProperty("persistence.size"));
        assertEquals("4Gi", values.getProperty("resources.limits.memory"));
        boolean needsAdministrator = List.of("MYSQL", "MONGODB", "CASSANDRA").contains(engine);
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
        values.stringPropertyNames().stream()
                .filter(name -> name.toLowerCase().contains("password") || name.contains("credentials"))
                .forEach(name -> assertFalse(values.getProperty(name).isBlank(), name + " is empty"));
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
        assertEquals(2, files.size());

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
        String before = files.values().iterator().next();

        assertThrows(DatabaseAlreadyExistsException.class,
                () -> service.deploySingleDatabase(NAMESPACE, singlePayload("POSTGRESQL")));

        assertEquals(before, files.values().iterator().next());
        service.deploySingleDatabase("ws-someone-else", singlePayload("POSTGRESQL"));
        assertEquals(2, files.size());
    }

    @Test
    void credentialsAreNeverStoredInTheRegistry() {
        service.deploySingleDatabase(NAMESPACE, singlePayload("MYSQL"));
        service.deployClusterDatabase(NAMESPACE, clusterPayload("MONGODB"));

        assertFalse(registry.entries.toString().contains("S3cret-value"));
        assertFalse(registry.entries.toString().contains("word1"));
    }

    private final class FakeRepository implements GitOpsRepositoryPort {
        @Override public String commitFile(String path, String content, String message) {
            return commitFileToRepo(getRepoUrl(), path, content, message);
        }
        @Override public String commitFileToRepo(String repo, String path, String content, String message) {
            files.put(repo + "|" + path, content);
            return "abcdef1234";
        }
        @Override public void deleteFile(String path, String message) {
            deleteFileFromRepo(getRepoUrl(), path, message);
        }
        @Override public void deleteFileFromRepo(String repo, String path, String message) {
            if (gitHubIsDown) throw new IllegalStateException("GitHub is down");
            files.remove(repo + "|" + path);
        }
        @Override public List<String> listFiles(String repo) {
            return files.keySet().stream().filter(key -> key.startsWith(repo + "|")).map(key -> key.substring(repo.length() + 1)).toList();
        }
        @Override public String getRepoUrl() { return "ha-repo"; }
        @Override public String getSingleDbRepoUrl() { return "single-repo"; }
        @Override public String getDefaultRevision() { return "master"; }
        @Override public String getBlueprintsRepoUrl() { return "blueprints"; }
        @Override public String getHaDbChartPath() { return "chart"; }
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
        @Override public void delete(Entry entry) { entries.remove(entry); }
    }
}

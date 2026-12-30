package co.istad.dbaas.service;

import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Change;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.NewPassword;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Ref;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Size;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort.Entry;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort.Kind;
import co.istad.dbaas.service.port.output.GitOpsRepositoryPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChangeDatabaseServiceImplTest {

    private static final String CLUSTER = "cluster-87c87dd4-e2c3-4ebd-8905-d9367df4c34a";
    private static final Ref CLUSTER_REF = Ref.cluster("ws-a", "ha");

    private final Map<String, String> files = new HashMap<>();
    private final List<Entry> saved = new ArrayList<>();
    private final List<String> commits = new ArrayList<>();
    private final GitOpsRepositoryPort gitHub = mock(GitOpsRepositoryPort.class);
    private final GitOpsDeploymentRegistryPort registry = mock(GitOpsDeploymentRegistryPort.class);
    private final GitOpsDbClusterServiceImpl deployments = new GitOpsDbClusterServiceImpl(gitHub, registry);
    private final ChangeDatabaseServiceImpl changes = new ChangeDatabaseServiceImpl(gitHub, registry);

    @BeforeEach
    void setUp() {
        when(gitHub.getSingleDbRepoUrl()).thenReturn("single");
        when(gitHub.getRepoUrl()).thenReturn("cluster");
        when(gitHub.getDefaultRevision()).thenReturn("master");
        when(gitHub.commitChanges(any(), any(), any())).thenAnswer(call -> {
            Map<String, String> changed = call.getArgument(1);
            changed.forEach((path, content) -> files.put(call.getArgument(0) + ":" + path, content));
            commits.add(call.getArgument(2));
            return "abc";
        });
        when(gitHub.readFile(any(), any())).thenAnswer(call -> files.get(call.getArgument(0) + ":" + call.getArgument(1)));
        doAnswer(call -> {
            Entry entry = call.getArgument(0);
            saved.removeIf(old -> old.releaseName().equals(entry.releaseName()));
            saved.add(entry);
            return null;
        }).when(registry).save(any());
        when(registry.findByDeploymentId(anyString())).thenAnswer(call ->
                saved.stream().filter(entry -> call.getArgument(0).equals(entry.deploymentId())).findFirst());
        when(registry.findAll(any(), any())).thenAnswer(call ->
                saved.stream().filter(entry -> entry.kind() == call.getArgument(0)).toList());
    }

    private Ref single(String engine, boolean internet) {
        deployments.deploySingleDatabase("ws-a", Map.of("deploymentId", "1", "releaseName", "shop", "targetClusterName", CLUSTER,
                "externalAccess", internet, "database", Map.of("engine", engine, "version", "7.0", "storageSize", "20Gi",
                        "databaseName", "shop", "username", "shop_user", "password", "First-Pass-123", "profile", "SMALL_1C_2G")));
        commits.clear();
        return Ref.single("1");
    }

    private Ref cluster(String engine) {
        deployments.deployClusterDatabase("ws-a", Map.of("releaseName", "ha", "targetClusterName", CLUSTER,
                "database", Map.of("engine", engine, "instances", 3, "databaseName", "shop", "password", "First-Pass-123")));
        commits.clear();
        return CLUSTER_REF;
    }

    @SuppressWarnings("unchecked")
    private Object value(String... path) {
        Object current = DatabaseValuesRenderer.parse(files.entrySet().stream()
                .filter(file -> file.getKey().endsWith("/values.yaml")).findFirst().orElseThrow().getValue());
        for (String key : path) {
            current = ((Map<String, Object>) current).get(key);
        }
        return current;
    }

    @Test
    void changesOnlyWhatWasAsked() {
        Ref ref = single("MONGODB", true);
        Object auth = value("auth");
        changes.change(ref, new Change("LARGE_4C_8G", null, null, null, null));

        assertEquals("8Gi", value("resources", "limits", "memory"));
        assertEquals(auth, value("auth"));
        assertEquals("20Gi", value("persistence", "size"));
        assertEquals("shop-db-ws-a.c-87c87dd4.seang.shop", value("externalAccess", "host"));
        assertEquals("LARGE_4C_8G", saved.getFirst().details().get("profile"));

        changes.change(ref, new Change("LARGE_4C_8G", null, null, null, null));
        assertEquals(1, commits.size(), "nothing new to save");
    }

    @Test
    void upgradesButNeverGoesBack() {
        Ref ref = single("MONGODB", false);
        changes.change(ref, new Change(null, null, null, null, "8.0"));
        assertEquals("8.0", value("image", "tag"));
        assertEquals("8.0", saved.getFirst().details().get("version"));
        for (String wrong : List.of("7.0", "8.0", "9.0", "latest")) {
            assertThrows(IllegalArgumentException.class, () -> changes.change(ref, new Change(null, null, null, null, wrong)));
        }
    }

    @Test
    void keepsADatabaseOnTheInternetReachable() {
        Ref ref = single("MONGODB", true);
        assertThrows(IllegalArgumentException.class, () -> changes.change(ref, new Change(null, null, null, true, null)));
        assertTrue(commits.isEmpty());
    }

    @Test
    void changesThePasswordInTheDatabaseAndInItsFile() {
        Ref ref = single("MONGODB", true);
        List<String> scripts = new ArrayList<>();
        assertEquals("First-Pass-123", changes.currentPassword(ref));
        NewPassword changed = changes.changePassword(ref, null, (database, container, script) -> {
            assertEquals("mongodb", container);
            assertEquals("First-Pass-123", value("auth", "password"), "the file comes second");
            scripts.add(script);
        });
        assertEquals(1, scripts.size());
        assertTrue(scripts.getFirst().contains(changed.password()));
        assertEquals(changed.password(), value("auth", "password"));
        assertEquals(changed.password(), changes.currentPassword(ref), "the console must not keep the old one");
        assertFalse(saved.toString().contains(changed.password()), "passwords do not belong in the registry");
    }

    @Test
    void putsTheOldPasswordBackWhenItCannotBeSaved() {
        Ref ref = single("MYSQL", false);
        List<String> scripts = new ArrayList<>();
        doThrow(new IllegalStateException("GitHub is down")).when(gitHub).commitChanges(any(), any(), any());
        assertThrows(IllegalStateException.class,
                () -> changes.changePassword(ref, "Second-Pass-123", (database, container, script) -> scripts.add(script)));
        assertEquals(2, scripts.size());
        assertTrue(scripts.get(1).contains("First-Pass-123"));
        assertEquals("First-Pass-123", value("auth", "password"));
    }

    @Test
    void refusesAPasswordTheDatabaseCannotUse() {
        Ref open = single("MONGODB", true);
        for (String wrong : List.of("short", "alllowercase123", "First-Pass-123", "Line\nBreak-12345", "Shop_User-12345")) {
            assertThrows(IllegalArgumentException.class,
                    () -> changes.changePassword(open, wrong, (database, container, script) -> fail("must not run")), wrong);
        }
    }

    @Test
    void refusesAMySqlPasswordThatWouldCreateNoUser() {
        Ref ref = single("MYSQL", false);
        for (String wrong : List.of("It's-wrong-123", "Back\\slash-123")) {
            assertThrows(IllegalArgumentException.class,
                    () -> changes.changePassword(ref, wrong, (database, container, script) -> fail("must not run")), wrong);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"POSTGRESQL", "MYSQL", "MONGODB"})
    void changesAClusterThroughItsFile(String engine) {
        Ref ref = cluster(engine);
        String section = engine.toLowerCase();
        changes.change(ref, new Change(null, new Size("500m", "1Gi", "2", "4Gi"), 5, null, null));
        assertEquals(5, value(section, "cluster", "instances"));
        assertEquals("4Gi", value(section, "cluster", "resources", "limits", "memory"));
        assertEquals(5, saved.getFirst().details().get("instances"));

        NewPassword changed = changes.changePassword(ref, "Second-Pass-123", (database, container, script) -> fail("the operator does it"));
        assertTrue(value(section, "credentials").toString().contains(changed.password()));
        assertFalse(value(section, "credentials").toString().contains("First-Pass-123"));

        for (int wrong : engine.equals("POSTGRESQL") ? new int[]{1, 10} : new int[]{1, 4, 11}) {
            assertThrows(IllegalArgumentException.class, () -> changes.change(ref, new Change(null, null, wrong, null, null)));
        }
        assertThrows(IllegalArgumentException.class, () -> changes.change(ref, new Change(null, new Size("1", "x\ny: z", "1", "1Gi"), null, null, null)));
        assertThrows(IllegalArgumentException.class, () -> changes.change(ref, new Change(null, null, null, null, "18")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"REDIS", "CASSANDRA"})
    void saysWhatAClusterCannotDo(String engine) {
        Ref ref = cluster(engine);
        assertThrows(IllegalArgumentException.class, () -> changes.changePassword(ref, "Second-Pass-123", null));
        assertThrows(IllegalArgumentException.class, () -> changes.change(ref, new Change(null, null, 5, null, null)));
        assertTrue(commits.isEmpty());
    }

    @Test
    void savesOnlyItsOwnSettings() {
        Ref ref = single("REDIS", false);
        changes.saveSettings(ref, new LinkedHashMap<>(Map.of("protectFromDelete", true, "alias", "Main", "gitopsPath", "elsewhere")));
        assertEquals("Main", saved.getFirst().details().get("alias"));
        assertNotEquals("elsewhere", saved.getFirst().details().get("gitopsPath"));
        assertTrue(commits.isEmpty(), "these settings are only for A8S");

        changes.saveSettings(ref, Map.of("protectFromDelete", false));
        assertEquals(false, saved.getFirst().details().get("protectFromDelete"));
        assertEquals("Main", saved.getFirst().details().get("alias"));
    }

    @Test
    void knowsOnlyRegisteredDatabases() {
        assertThrows(NoSuchElementException.class, () -> changes.change(Ref.single("other"), new Change("SMALL_1C_2G", null, null, null, null)));
        cluster("MYSQL");
        assertThrows(NoSuchElementException.class, () -> changes.saveSettings(Ref.cluster("ws-a", "other"), Map.of()));
    }
}

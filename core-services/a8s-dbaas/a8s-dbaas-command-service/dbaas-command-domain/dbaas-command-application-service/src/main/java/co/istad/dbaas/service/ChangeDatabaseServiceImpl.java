package co.istad.dbaas.service;

import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort.Entry;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort.Kind;
import co.istad.dbaas.service.port.output.GitOpsRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

@Service
@RequiredArgsConstructor
@Slf4j
public class ChangeDatabaseServiceImpl implements ChangeDatabaseUseCase {

    private static final String QUANTITY = "[1-9][0-9]{0,6}(m|Mi|Gi)?";
    private static final int MAX_SERVERS = 9;
    private static final Set<String> SETTINGS = Set.of("alias", "operatorNote", "maintenanceMode", "protectFromDelete");

    private final GitOpsRepositoryPort gitOpsRepositoryPort;
    private final GitOpsDeploymentRegistryPort registry;
    /** Two changes of one database at the same time would undo each other. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();
    /** So that not every click in the console asks GitHub. */
    private final Map<String, String> passwords = new ConcurrentHashMap<>();

    @Override
    public Map<String, Object> change(Ref ref, Change change) {
        return locked(ref, entry -> {
            String engine = text(entry, "engine");
            boolean single = entry.kind() == Kind.SINGLE;
            Map<String, Object> values = readValues(entry);
            String before = DatabaseValuesRenderer.render(single, values);
            Map<String, Object> details = new LinkedHashMap<>(entry.details());

            if (single && change.profile() != null) {
                values.put("resources", DatabaseValuesRenderer.Resources.forSingle(engine, change.profile()).toValues());
                details.put("profile", change.profile());
            }
            if (single && change.networkPolicy() != null) {
                if (change.networkPolicy() && entry.details().get("externalHost") != null) {
                    throw new IllegalArgumentException("A database with internet access cannot be closed to other networks.");
                }
                section(values, "networkPolicy").put("enabled", change.networkPolicy());
                details.put("networkPolicyEnabled", change.networkPolicy());
            }
            if (change.version() != null) {
                Object current = section(values, "image").get("tag");
                DatabaseVersions.requireUpgrade(single ? engine : "", String.valueOf(current), change.version());
                section(values, "image").put("tag", change.version());
                details.put("version", change.version());
            }
            if (!single && change.size() != null) {
                Size size = change.size();
                for (String quantity : new String[]{size.cpuRequest(), size.memoryRequest(), size.cpuLimit(), size.memoryLimit()}) {
                    if (quantity == null || !quantity.matches(QUANTITY)) {
                        throw new IllegalArgumentException("Choose one of the offered sizes.");
                    }
                }
                clusterSection(values, engine).put("resources", new DatabaseValuesRenderer.Resources(
                        size.cpuRequest(), size.memoryRequest(), size.cpuLimit(), size.memoryLimit()).toValues());
                details.put("profile", change.profile());
            }
            if (!single && change.servers() != null && !change.servers().equals(clusterSection(values, engine).get("instances"))) {
                requireValidServers(engine, change.servers());
                clusterSection(values, engine).put("instances", change.servers());
                details.put("instances", change.servers());
            }

            if (!DatabaseValuesRenderer.render(single, values).equals(before)) {
                commit(entry, values, "change");
            }
            save(entry, details);
            return details;
        });
    }

    @Override
    public NewPassword changePassword(Ref ref, String requested, ScriptRunner runner) {
        return locked(ref, entry -> {
            String engine = text(entry, "engine");
            String username = text(entry, "username");
            String password = GitOpsDbClusterServiceImpl.resolvePassword(engine, requested);
            if (password.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("A password cannot contain line breaks or other control characters.");
            }
            GitOpsDbClusterServiceImpl.requireValidLogin(engine, text(entry, "databaseName"), username, password);
            if (entry.details().get("externalHost") != null) {
                GitOpsDbClusterServiceImpl.requirePublicPassword(username, password);
            }

            Map<String, Object> values = readValues(entry);
            if (entry.kind() == Kind.CLUSTER) {
                clusterPassword(values, engine, password);
                commit(entry, values, "change the password of");
                passwords.remove(ref.toString());
                return new NewPassword(username, password);
            }

            String old = String.valueOf(section(values, "auth").put("password", password));
            if (old.equals(password)) {
                throw new IllegalArgumentException("This is already the password. Choose another one.");
            }
            String container = DatabasePasswordScript.containerOf(engine);
            String databaseName = text(entry, "databaseName");
            try {
                runner.run(entry.details(), container, DatabasePasswordScript.of(engine, username, databaseName, old, password));
                commit(entry, values, "change the password of");
                passwords.remove(ref.toString());
            } catch (RuntimeException ex) {
                // The database and its file must agree, or the next restart brings the other password.
                try {
                    runner.run(entry.details(), container, DatabasePasswordScript.of(engine, username, databaseName, password, old));
                } catch (RuntimeException undo) {
                    log.warn("Could not confirm the old password of {}/{}: {}", entry.namespace(), entry.releaseName(), undo.getMessage());
                }
                throw ex;
            }
            return new NewPassword(username, password);
        });
    }

    @Override
    public String currentPassword(Ref ref) {
        Entry entry = find(ref);
        return passwords.computeIfAbsent(ref.toString(), key -> {
            Map<String, Object> values = readValues(entry);
            if (entry.kind() == Kind.SINGLE) {
                return String.valueOf(section(values, "auth").get("password"));
            }
            String engine = text(entry, "engine");
            Map<String, Object> settings = section(values, engine.toLowerCase(Locale.ROOT));
            return String.valueOf(engine.equals("REDIS") ? section(settings, "auth").get("password")
                    : section(settings, "credentials").get(clusterPasswordKey(engine)));
        });
    }

    @Override
    public Map<String, Object> saveSettings(Ref ref, Map<String, Object> settings) {
        return locked(ref, entry -> {
            Map<String, Object> details = new LinkedHashMap<>(entry.details());
            settings.forEach((name, value) -> {
                if (SETTINGS.contains(name) && value != null) {
                    details.put(name, value);
                }
            });
            save(entry, details);
            return details;
        });
    }

    private <T> T locked(Ref ref, Function<Entry, T> work) {
        synchronized (locks.computeIfAbsent(ref.toString(), key -> new Object())) {
            return work.apply(find(ref));
        }
    }

    private Entry find(Ref ref) {
        return (ref.clusterId() == null
                ? registry.findByDeploymentId(ref.deploymentId()).filter(entry -> entry.kind() == Kind.SINGLE)
                : registry.findAll(Kind.CLUSTER, ref.namespace().toLowerCase(Locale.ROOT)).stream()
                        .filter(entry -> entry.releaseName().equals(ref.clusterId())).findFirst())
                .orElseThrow(() -> new NoSuchElementException("This database is not known."));
    }

    private static void requireValidServers(String engine, int servers) {
        if (!Set.of("POSTGRESQL", "MYSQL", "MONGODB").contains(engine)) {
            throw new IllegalArgumentException("The number of servers of this database cannot be changed.");
        }
        if (servers < 3 || servers > MAX_SERVERS || !engine.equals("POSTGRESQL") && servers % 2 == 0) {
            throw new IllegalArgumentException(engine.equals("POSTGRESQL")
                    ? "Choose 3 to 9 servers." : "Choose 3, 5, 7 or 9 servers, so that they can always agree.");
        }
    }

    private static void clusterPassword(Map<String, Object> values, String engine, String password) {
        Map<String, Object> settings = section(values, engine.toLowerCase(Locale.ROOT));
        if (password.equals(section(settings, "credentials").put(clusterPasswordKey(engine), password))) {
            throw new IllegalArgumentException("This is already the password. Choose another one.");
        }
    }

    private static String clusterPasswordKey(String engine) {
        return switch (engine) {
            case "POSTGRESQL" -> "admin";
            case "MYSQL" -> "rootPassword";
            case "MONGODB" -> "databaseAdminPassword";
            // Their operators read the password only when the cluster is created.
            default -> throw new IllegalArgumentException("The password of this database cluster cannot be changed yet.");
        };
    }

    private Map<String, Object> readValues(Entry entry) {
        return DatabaseValuesRenderer.parse(gitOpsRepositoryPort.readFile(repositoryOf(entry), text(entry, "gitopsPath")));
    }

    private void commit(Entry entry, Map<String, Object> values, String action) {
        gitOpsRepositoryPort.commitChanges(repositoryOf(entry),
                Map.of(text(entry, "gitopsPath"), DatabaseValuesRenderer.render(entry.kind() == Kind.SINGLE, values)),
                String.format("feat(dbaas): %s %s/%s", action, entry.namespace(), entry.releaseName()));
    }

    private void save(Entry entry, Map<String, Object> details) {
        registry.save(new Entry(entry.kind(), entry.deploymentId(), entry.targetClusterName(), entry.namespace(),
                entry.releaseName(), details));
    }

    private String repositoryOf(Entry entry) {
        return entry.kind() == Kind.SINGLE ? gitOpsRepositoryPort.getSingleDbRepoUrl() : gitOpsRepositoryPort.getRepoUrl();
    }

    private static Map<String, Object> clusterSection(Map<String, Object> values, String engine) {
        return section(section(values, engine.toLowerCase(Locale.ROOT)), "cluster");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> values, String name) {
        return (Map<String, Object>) values.computeIfAbsent(name, key -> new LinkedHashMap<String, Object>());
    }

    private static String text(Entry entry, String key) {
        Object value = entry.details().get(key);
        return value == null ? "" : value.toString();
    }
}

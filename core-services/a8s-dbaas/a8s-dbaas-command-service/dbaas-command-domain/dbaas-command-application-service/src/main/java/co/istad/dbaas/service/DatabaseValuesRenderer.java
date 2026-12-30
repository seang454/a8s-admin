package co.istad.dbaas.service;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the values.yaml files read by the charts in a8s-blueprints/databases, and the Argo CD
 * Applications that release them. The value keys must match those charts: Helm silently ignores
 * a key it does not know.
 */
final class DatabaseValuesRenderer {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String PASSWORD_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";

    private DatabaseValuesRenderer() {}

    record Resources(String cpuRequest, String memoryRequest, String cpuLimit, String memoryLimit) {

        /** Sizes offered for a single database. */
        static Resources forSingle(String engine, String profile) {
            return switch (profile == null ? "" : profile) {
                // Oracle keeps 1.6 GB for itself; with 2Gi it reads from the disk all the time and never becomes ready.
                case "SMALL_1C_2G" -> engine.equals("ORACLE")
                        ? new Resources("250m", "2Gi", "1", "3Gi")
                        : new Resources("250m", "512Mi", "1", "2Gi");
                case "MEDIUM_2C_4G" -> new Resources("500m", "1Gi", "2", "4Gi");
                case "LARGE_4C_8G" -> new Resources("1", "2Gi", "4", "8Gi");
                case "XLARGE_8C_16G" -> new Resources("2", "4Gi", "8", "16Gi");
                default -> switch (engine) {
                    // The chart gives Cassandra a 512 MB heap, so a 512Mi limit kills it at startup.
                    case "CASSANDRA" -> new Resources("250m", "1Gi", "1", "2Gi");
                    // SQL Server does not start with less than 2 GB.
                    case "SQLSERVER" -> new Resources("250m", "1Gi", "1", "2Gi");
                    case "ORACLE" -> new Resources("250m", "2Gi", "1", "3Gi");
                    case "MYSQL", "MONGODB" -> new Resources("100m", "512Mi", "500m", "1Gi");
                    default -> new Resources("100m", "256Mi", "500m", "512Mi");
                };
            };
        }

        Map<String, Object> toValues() {
            return map(
                    "requests", map("cpu", cpuRequest, "memory", memoryRequest),
                    "limits", map("cpu", cpuLimit, "memory", memoryLimit));
        }
    }

    record Single(
            String engine, String releaseName, String version, String databaseName, String username, String password,
            String storageSize, String storageClass, Resources resources, String externalHost, Integer externalPort
    ) {}

    record Cluster(
            String engine, String releaseName, String version, int instances, String databaseName, String username,
            String password, String storageSize, String storageClass, Resources resources, boolean walVolume,
            int haproxySize, boolean backupEnabled, String backupSchedule, String externalHost,
            Integer externalPort
    ) {}

    record Application(
            String name, String targetClusterName, String namespace, String releaseName,
            String valuesRepo, String defaultValuesPath, String valuesPath,
            String chartRepo, String chartPath, String revision
    ) {}

    static String chartFor(String engine) {
        return switch (engine) {
            case "POSTGRESQL" -> "a8s-postgresql";
            case "MYSQL" -> "a8s-mysql";
            case "MONGODB" -> "a8s-mongodb";
            case "REDIS" -> "a8s-redis";
            case "CASSANDRA" -> "a8s-cassandra";
            case "SQLSERVER" -> "a8s-sqlserver";
            case "ORACLE" -> "a8s-oracle";
            default -> throw new IllegalArgumentException("Unsupported database engine: " + engine);
        };
    }

    static String renderSingle(Single db) {
        Map<String, Object> auth = map(
                "createSecret", true,
                "database", db.databaseName(),
                "username", db.username(),
                "password", db.password());
        if (List.of("MYSQL", "MONGODB", "CASSANDRA", "SQLSERVER", "ORACLE").contains(db.engine())) {
            // These charts refuse to render without their own administrator password.
            // SQL Server only takes one with several kinds of characters, which a random one may miss.
            auth.put("rootPassword", randomPassword() + (db.engine().equals("SQLSERVER") ? "Aa1" : ""));
        }
        Map<String, Object> persistence = map("enabled", true, "size", db.storageSize());
        if (db.storageClass() != null && !db.storageClass().isBlank()) {
            persistence.put("storageClassName", db.storageClass());
        }
        Map<String, Object> values = map(
                "fullnameOverride", db.releaseName(),
                "image", map("tag", db.version()),
                "auth", auth,
                "persistence", persistence,
                "resources", db.resources().toValues(),
                "networkPolicy", map("enabled", false));
        if (db.externalHost() != null) {
            values.put("externalAccess", map("enabled", true, "host", db.externalHost(), "port", db.externalPort()));
        }
        return render(true, values);
    }

    /** Reads a file that {@link #render} wrote, so that one setting can be changed and the others stay. */
    static Map<String, Object> parse(String yaml) {
        return new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
    }

    static String render(boolean single, Map<String, Object> values) {
        return toYaml(single ? "Managed by A8S (gitops-db-single)" : "Managed by A8S (db-cluster-gitops)", values);
    }

    static String renderCluster(Cluster db) {
        Map<String, Object> cluster = map("instances", db.instances(), "resources", db.resources().toValues());
        Map<String, Object> storage = map("size", db.storageSize(), "storageClass", db.storageClass());
        Map<String, Object> backup = map("enabled", db.backupEnabled());
        Map<String, Object> engine = map("enabled", true, "cluster", cluster, "storage", storage);

        switch (db.engine()) {
            case "POSTGRESQL" -> {
                if (db.version() != null && db.version().matches("\\d{2}(\\.\\d+)?")) {
                    cluster.put("imageName", "ghcr.io/cloudnative-pg/postgresql:" + db.version());
                }
                cluster.put("bootstrap", map("database", db.databaseName(), "owner", db.username()));
                storage.put("wal", map("enabled", db.walVolume()));
                engine.put("tls", map("enabled", false));
                engine.put("credentials", map("superuser", randomPassword(), "admin", db.password()));
                if (db.backupSchedule() != null) {
                    // CloudNativePG schedules start with a seconds field.
                    backup.put("schedule", map("cron", "0 " + db.backupSchedule()));
                }
                engine.put("backup", backup);
            }
            case "MYSQL" -> {
                engine.put("haproxy", map("size", db.haproxySize()));
                engine.put("credentials", map(
                        "rootPassword", db.password(),
                        "replicationPassword", randomPassword(),
                        "monitorPassword", randomPassword(),
                        "clusterCheckPassword", randomPassword()));
                if (db.backupSchedule() != null) {
                    backup.put("schedule", map("cron", db.backupSchedule()));
                }
                engine.put("backup", backup);
            }
            case "MONGODB" -> {
                engine.put("credentials", map(
                        "databaseAdminUser", db.username(),
                        "databaseAdminPassword", db.password(),
                        "clusterAdminPassword", randomPassword(),
                        "userAdminPassword", randomPassword(),
                        "clusterMonitorPassword", randomPassword(),
                        "backupPassword", randomPassword(),
                        "replicationKey", randomPassword()));
                if (db.backupSchedule() != null) {
                    backup.put("task", map("schedule", db.backupSchedule()));
                }
                engine.put("backup", backup);
            }
            case "REDIS" -> engine.put("auth", map("password", db.password()));
            case "CASSANDRA" -> {
                cluster.put("config", map("clusterName", db.releaseName() + "-cassandra"));
                engine.put("credentials", map("username", db.username(), "password", db.password()));
                if (db.backupSchedule() != null) {
                    backup.put("schedule", map("cron", db.backupSchedule()));
                }
                engine.put("backup", backup);
            }
            default -> throw new IllegalArgumentException("Unsupported database cluster engine: " + db.engine());
        }

        // The chart's own default is one fixed public hostname for every cluster.
        engine.put("externalAccess", map("enabled", false, "publicHostnames", List.of()));

        return render(false, map(
                "ingress", map("className", "traefik"),
                "traefikTcpGateway", map("enabled", false),
                "publicAccess", map(
                        "enabled", db.externalHost() != null, "host", db.externalHost(), "port", db.externalPort()),
                db.engine().toLowerCase(java.util.Locale.ROOT), engine));
    }

    /**
     * The Argo CD Application for one database. It must live in the target cluster's namespace on the
     * hub, because argocd-agent only hands a cluster the Applications found there. An ApplicationSet
     * cannot do that: it always creates Applications in its own namespace.
     */
    static String renderApplication(Application app) {
        return toYaml("Managed by A8S", map(
                "apiVersion", "argoproj.io/v1alpha1",
                "kind", "Application",
                "metadata", map(
                        "name", app.name(),
                        "namespace", app.targetClusterName(),
                        "finalizers", List.of("resources-finalizer.argocd.argoproj.io"),
                        "labels", map("app.kubernetes.io/managed-by", "argocd")),
                "spec", map(
                        "project", "default",
                        "destination", map("name", app.targetClusterName(), "namespace", app.namespace()),
                        "sources", List.of(
                                map("repoURL", app.valuesRepo(), "targetRevision", app.revision(), "ref", "uservalues"),
                                map(
                                        "repoURL", app.chartRepo(),
                                        "targetRevision", app.revision(),
                                        "path", app.chartPath(),
                                        "helm", map(
                                                "releaseName", app.releaseName(),
                                                "valueFiles", List.of(
                                                        "$uservalues/" + app.defaultValuesPath(),
                                                        "$uservalues/" + app.valuesPath())))),
                        "syncPolicy", map(
                                "automated", map("prune", true, "selfHeal", true),
                                "syncOptions", List.of(
                                        "CreateNamespace=true", "PrunePropagationPolicy=foreground", "PruneLast=true")))));
    }

    /** With upper and lower case letters and a number, as a database on the internet needs. */
    static String randomPassword() {
        while (true) {
            StringBuilder password = new StringBuilder(24);
            for (int i = 0; i < 24; i++) {
                password.append(PASSWORD_CHARS.charAt(RANDOM.nextInt(PASSWORD_CHARS.length())));
            }
            if (password.toString().matches("(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9]).*")) {
                return password.toString();
            }
        }
    }

    private static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    private static String toYaml(String comment, Map<String, Object> values) {
        StringBuilder yaml = new StringBuilder("# ").append(comment).append('\n');
        append(yaml, values, 0);
        return yaml.toString();
    }

    private static void append(StringBuilder yaml, Map<?, ?> values, int depth) {
        values.forEach((key, value) -> {
            yaml.append("  ".repeat(depth)).append(key).append(':');
            if (value instanceof Map<?, ?> nested) {
                yaml.append('\n');
                append(yaml, nested, depth + 1);
            } else if (value instanceof List<?> items && !items.isEmpty() && items.get(0) instanceof Map<?, ?>) {
                yaml.append('\n');
                for (Object item : items) {
                    int start = yaml.length();
                    append(yaml, (Map<?, ?>) item, depth + 2);
                    // The first key of each entry follows its dash.
                    yaml.replace(start + 2 * (depth + 1), start + 2 * (depth + 2), "- ");
                }
            } else {
                yaml.append(' ').append(scalar(value)).append('\n');
            }
        });
    }

    /** Every string is quoted and escaped, so user input can never add keys to the file. */
    private static String scalar(Object value) {
        if (value instanceof Boolean || value instanceof Integer) {
            return value.toString();
        }
        if (value instanceof List<?> items) {
            List<String> parts = new ArrayList<>();
            items.forEach(item -> parts.add(scalar(item)));
            return "[" + String.join(", ", parts) + "]";
        }
        StringBuilder quoted = new StringBuilder("\"");
        for (char c : String.valueOf(value == null ? "" : value).toCharArray()) {
            switch (c) {
                case '"' -> quoted.append("\\\"");
                case '\\' -> quoted.append("\\\\");
                default -> {
                    if (c < 0x20 || c == 0x7f || c == 0x85 || c == 0x2028 || c == 0x2029) {
                        quoted.append(String.format("\\u%04x", (int) c));
                    } else {
                        quoted.append(c);
                    }
                }
            }
        }
        return quoted.append('"').toString();
    }
}

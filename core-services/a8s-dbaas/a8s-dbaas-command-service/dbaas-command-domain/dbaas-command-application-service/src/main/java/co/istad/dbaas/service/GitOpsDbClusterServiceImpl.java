package co.istad.dbaas.service;

import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort.Entry;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort.Kind;
import co.istad.dbaas.service.port.output.GitOpsRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Application Service implementing GitOpsDbClusterUseCase.
 * Commits a values.yaml and an Argo CD Application per database to the GitOps repositories. The
 * root application there syncs the Application, which releases the matching a8s-blueprints chart.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GitOpsDbClusterServiceImpl implements GitOpsDbClusterUseCase {

    /** Their encrypted connections can share port 443 with the websites, so no other port has to be opened. */
    private static final Set<String> SHARED_PORT_ENGINES = Set.of("POSTGRESQL", "MONGODB", "REDIS");
    private static final int SHARED_PORT = 443;
    /** Every other public database gets a port of its own from this range, which the firewall must let through. */
    private static final int FIRST_OWN_PORT = 31000;
    private static final int LAST_OWN_PORT = 31100;
    private static final Set<String> RESERVED_LOGINS =
            Set.of("SA", "DBO", "GUEST", "PUBLIC", "SYS", "SYSTEM", "PDBADMIN", "DBSNMP", "OUTLN", "XDB", "ADMIN");
    private static final Set<String> RESERVED_DATABASES =
            Set.of("MASTER", "MODEL", "MSDB", "TEMPDB", "FREE", "FREEPDB1", "PDB$SEED");

    private final GitOpsRepositoryPort gitOpsRepositoryPort;
    private final GitOpsDeploymentRegistryPort registry;
    /** Ports of databases that are being created right now, so that two of them never get the same one. */
    private final Set<String> portsInCreation = ConcurrentHashMap.newKeySet();

    @Override
    public Optional<String> findTargetCluster(Map<String, Object> payload) {
        Map<String, Object> platformConfig = asMap(asMap(payload.get("cluster")).get("platformConfig"));
        return Optional.ofNullable(firstNonBlank(
                asString(platformConfig.get("targetClusterName")),
                asString(payload.get("targetClusterName")),
                asString(payload.get("targetClusterId"))
        ));
    }

    @Override
    public Map<String, Object> deployClusterDatabase(String namespace, Map<String, Object> payload) {
        String normalizedNamespace = sanitizeSlug(namespace, "default");
        Map<String, Object> clusterMap = asMap(payload.get("cluster"));
        Map<String, Object> platformConfig = asMap(clusterMap.get("platformConfig"));
        Map<String, Object> databaseMap = asMap(payload.get("database"));

        String rawName = firstNonBlank(
                asString(clusterMap.get("name")),
                asString(payload.get("releaseName")),
                "db-cluster"
        );
        String releaseName = sanitizeSlug(
                firstNonBlank(asString(payload.get("releaseName")), rawName),
                "db-cluster"
        );
        String targetClusterName = requireTargetCluster(findTargetCluster(payload).orElse(null));
        requireNewDatabase(Kind.CLUSTER, targetClusterName, normalizedNamespace, releaseName);

        String engine = firstNonBlank(asString(databaseMap.get("engine")), "POSTGRESQL").toUpperCase(Locale.ROOT);
        if (engine.equals("CASSANDRA") && registry.findAll(Kind.CLUSTER, normalizedNamespace).stream().anyMatch(entry ->
                entry.targetClusterName().equals(targetClusterName) && "CASSANDRA".equals(entry.details().get("engine")))) {
            // Its operator names the data center "dc1", and a second one would take over the first.
            throw new IllegalArgumentException(
                    "This workspace already has a Cassandra cluster there, and only one fits. Delete it first, or create a single Cassandra database.");
        }
        int instances = asInt(databaseMap.get("instances"), 3);
        String storageSize = firstNonBlank(asString(databaseMap.get("storageSize")), "10Gi");
        String storageClass = firstNonBlank(asString(databaseMap.get("storageClass")), "longhorn");
        String databaseName = firstNonBlank(asString(databaseMap.get("databaseName")), "appdb");
        String username = switch (engine) {
            // These two charts create no application user, so report the account that really exists.
            case "MYSQL" -> "root";
            case "REDIS" -> "default";
            case "MONGODB" -> firstNonBlank(asString(databaseMap.get("username")), "databaseAdmin");
            case "CASSANDRA" -> firstNonBlank(asString(databaseMap.get("username")), "cassandra");
            default -> firstNonBlank(asString(databaseMap.get("username")), "appuser");
        };
        String password = resolvePassword(engine, clusterPassword(engine, payload, databaseMap));

        Map<String, Object> resourceMap = asMap(databaseMap.get("resource"));
        DatabaseValuesRenderer.Resources resources = new DatabaseValuesRenderer.Resources(
                firstNonBlank(asString(resourceMap.get("cpuRequest")), "250m"),
                firstNonBlank(asString(resourceMap.get("memRequest")), "512Mi"),
                firstNonBlank(asString(resourceMap.get("cpuLimit")), "1500m"),
                firstNonBlank(asString(resourceMap.get("memLimit")), "2Gi")
        );

        Map<String, Object> backupMap = asMap(databaseMap.get("backup"));
        String baseDomain = firstNonBlank(
                asString(platformConfig.get("platformDomain")),
                asString(payload.get("platformDomain")),
                "seang.shop"
        );
        // A requested host name is not used: on the port of the websites it could take over someone else's address.
        boolean externalAccess = asBoolean(
                payload.get("externalAccess") != null ? payload.get("externalAccess") : databaseMap.get("externalAccess"),
                false
        );
        String externalHost = externalAccess
                ? publicHost(releaseName + "-cluster-" + normalizedNamespace,
                        resolveClusterDomain(targetClusterName, baseDomain), username, password)
                : null;
        Integer externalPort = externalAccess ? takePublicPort(engine, targetClusterName) : null;
        try {
            String valuesYaml = DatabaseValuesRenderer.renderCluster(new DatabaseValuesRenderer.Cluster(
                    engine, releaseName, asString(databaseMap.get("version")), instances, databaseName, username, password,
                    storageSize, storageClass, resources,
                    asBoolean(asMap(databaseMap.get("postgresql")).get("walEnabled"), false),
                    asInt(asMap(databaseMap.get("mysql")).get("haproxySize"), 2),
                    asBoolean(backupMap.get("enabled"), false),
                    asString(backupMap.get("schedule")),
                    externalHost, externalPort
            ));

            String gitopsPath = String.format(
                    "db-cluster/clusters/%s/%s/%s/values.yaml",
                    targetClusterName, normalizedNamespace, releaseName
            );
            String applicationPath = applicationPathFor(gitopsPath);
            String commitSha = gitOpsRepositoryPort.commitChanges(
                    gitOpsRepositoryPort.getRepoUrl(),
                    databaseFiles(gitopsPath, valuesYaml, applicationPath, new DatabaseValuesRenderer.Application(
                            applicationName(gitopsPath, normalizedNamespace, releaseName),
                            targetClusterName, normalizedNamespace, releaseName,
                            gitOpsRepositoryPort.getRepoUrl(), "db-cluster/default/values.yaml", gitopsPath,
                            gitOpsRepositoryPort.getBlueprintsRepoUrl(), gitOpsRepositoryPort.getHaDbChartPath(),
                            gitOpsRepositoryPort.getDefaultRevision())),
                    String.format("feat(dbaas): deploy %s cluster %s/%s on %s",
                            engine.toLowerCase(Locale.ROOT), normalizedNamespace, releaseName, targetClusterName)
            );

            int port = defaultPortForEngine(engine);
            String internalHost = clusterServiceName(engine, releaseName) + "." + normalizedNamespace + ".svc";

            Map<String, Object> dbSummary = new LinkedHashMap<>();
            dbSummary.put("engine", engine);
            dbSummary.put("instances", instances);
            dbSummary.put("storageSize", storageSize);
            dbSummary.put("storageClass", storageClass);
            dbSummary.put("databaseName", databaseName);
            dbSummary.put("username", username);
            dbSummary.put("port", port);
            dbSummary.put("internalHost", internalHost);
            dbSummary.put("externalAccess", externalAccess);
            dbSummary.put("externalHost", externalHost);
            dbSummary.put("externalPort", externalPort);
            dbSummary.put("publicHostnames", externalAccess ? List.of(externalHost) : List.of());

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("clusterId", releaseName);
            record.put("name", rawName);
            record.put("releaseName", releaseName);
            record.put("namespace", normalizedNamespace);
            record.put("targetClusterName", targetClusterName);
            record.put("engine", engine);
            record.put("status", "SYNCING");
            record.put("successful", true);
            record.put("statusMessage",
                    "Committed GitOps values to " + gitopsPath + " (commit " + shortSha(commitSha)
                            + "). Argo CD will deploy it to " + targetClusterName + ".");
            record.put("readyPods", 0);
            record.put("totalPods", instances);
            record.put("servicePort", port);
            record.put("serviceHost", internalHost);
            record.put("internalHost", internalHost);
            record.put("databaseName", databaseName);
            record.put("username", username);
            record.put("version", asString(databaseMap.get("version")));
            record.put("storage", storageSize);
            record.put("storageType", storageClass);
            record.put("instances", instances);
            record.put("externalAccess", externalAccess);
            record.put("externalHost", externalHost);
            record.put("externalPort", externalPort);
            record.put("publicHostnames", externalAccess ? List.of(externalHost) : List.of());
            record.put("publicPort", externalPort);
            record.put("gitopsRepo", gitOpsRepositoryPort.getRepoUrl());
            record.put("gitopsBranch", gitOpsRepositoryPort.getDefaultRevision());
            record.put("gitopsPath", gitopsPath);
            record.put("applicationPath", applicationPath);
            record.put("gitopsCommitSha", commitSha);
            record.put("blueprintsRepo", gitOpsRepositoryPort.getBlueprintsRepoUrl());
            record.put("blueprintsChartPath", gitOpsRepositoryPort.getHaDbChartPath());
            record.put("createdAt", Instant.now().toString());
            record.put("database", dbSummary);

            registry.save(new Entry(Kind.CLUSTER, asString(payload.get("deploymentId")), targetClusterName,
                    normalizedNamespace, releaseName, record));
            return record;
        } finally {
            portsInCreation.remove(targetClusterName + ":" + externalPort);
        }
    }

    @Override
    public Optional<Placement> findPlacement(boolean cluster, String namespace, Map<String, Object> payload) {
        Map<String, Object> databaseMap = asMap(payload.get("database"));
        String releaseName = cluster
                ? sanitizeSlug(firstNonBlank(asString(payload.get("releaseName")), asString(asMap(payload.get("cluster")).get("name"))), "db-cluster")
                : sanitizeSlug(firstNonBlank(asString(payload.get("releaseName")), asString(databaseMap.get("name"))), "db-single");
        String engine = firstNonBlank(asString(databaseMap.get("engine")), "POSTGRESQL").toUpperCase(Locale.ROOT);
        Placement place = new Placement(requireTargetCluster(findTargetCluster(payload).orElse(null)),
                sanitizeSlug(namespace, "default"), releaseName, cluster ? engine : null);
        return registry.findAll(cluster ? Kind.CLUSTER : Kind.SINGLE, place.namespace()).stream()
                .anyMatch(entry -> entry.targetClusterName().equals(place.targetClusterName()) && entry.releaseName().equals(releaseName))
                ? Optional.empty() : Optional.of(place);
    }

    @Override
    public Map<String, Object> deploySingleDatabase(String namespace, Map<String, Object> payload) {
        String normalizedNamespace = sanitizeSlug(namespace, "default");
        Map<String, Object> databaseMap = asMap(payload.get("database"));

        String releaseName = sanitizeSlug(
                firstNonBlank(asString(payload.get("releaseName")), asString(databaseMap.get("name")), "db-single"),
                "db-single"
        );
        String targetClusterName = requireTargetCluster(
                asString(payload.get("targetClusterName")),
                asString(payload.get("targetClusterId"))
        );
        requireNewDatabase(Kind.SINGLE, targetClusterName, normalizedNamespace, releaseName);

        String engine = firstNonBlank(asString(databaseMap.get("engine")), "POSTGRESQL").toUpperCase(Locale.ROOT);
        String chartName = DatabaseValuesRenderer.chartFor(engine);
        String username = firstNonBlank(asString(databaseMap.get("username")), engine.equals("REDIS") ? "default" : "appuser");
        if (engine.equals("MYSQL") && username.equalsIgnoreCase("root")) {
            throw new IllegalArgumentException("Choose a username other than 'root': MySQL creates that account itself.");
        }

        String version = firstNonBlank(asString(databaseMap.get("version")), "16");
        String storageSize = firstNonBlank(asString(databaseMap.get("storageSize")), "10Gi");
        String databaseName = firstNonBlank(asString(databaseMap.get("databaseName")), releaseName.replace("-", "_"));
        if (engine.equals("REDIS") && !databaseName.matches("[0-9]|1[0-5]")) {
            databaseName = "0"; // its databases have numbers instead of names
        }
        String password = resolvePassword(engine, rawString(databaseMap.get("password")));
        requireValidLogin(engine, databaseName, username, password);
        boolean externalAccess = asBoolean(payload.get("externalAccess"), false);
        String externalHost = externalAccess
                ? publicHost(releaseName + "-db-" + normalizedNamespace,
                        resolveClusterDomain(targetClusterName, null), username, password)
                : null;
        Integer externalPort = externalAccess ? takePublicPort(engine, targetClusterName) : null;
        try {
            String valuesYaml = DatabaseValuesRenderer.renderSingle(new DatabaseValuesRenderer.Single(
                    engine, releaseName, version, databaseName, username, password, storageSize,
                    asString(databaseMap.get("storageClass")),
                    DatabaseValuesRenderer.Resources.forSingle(engine, asString(databaseMap.get("profile"))),
                    externalHost, externalPort
            ));

            String gitopsPath = String.format(
                    "db-single/clusters/%s/%s/%s/%s/values.yaml",
                    targetClusterName, normalizedNamespace, chartName, releaseName
            );
            String applicationPath = applicationPathFor(gitopsPath);
            String commitSha = gitOpsRepositoryPort.commitChanges(
                    gitOpsRepositoryPort.getSingleDbRepoUrl(),
                    databaseFiles(gitopsPath, valuesYaml, applicationPath, new DatabaseValuesRenderer.Application(
                            applicationName(gitopsPath, normalizedNamespace, releaseName),
                            targetClusterName, normalizedNamespace, releaseName,
                            gitOpsRepositoryPort.getSingleDbRepoUrl(), "db-single/default/values.yaml", gitopsPath,
                            gitOpsRepositoryPort.getBlueprintsRepoUrl(),
                            gitOpsRepositoryPort.getSingleDbChartRoot() + "/" + chartName,
                            gitOpsRepositoryPort.getDefaultRevision())),
                    String.format("feat(dbaas): deploy single %s %s/%s on %s",
                            engine.toLowerCase(Locale.ROOT), normalizedNamespace, releaseName, targetClusterName)
            );

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("releaseName", releaseName);
            record.put("namespace", normalizedNamespace);
            record.put("targetClusterName", targetClusterName);
            record.put("chartName", chartName);
            record.put("engine", engine);
            record.put("databaseName", databaseName);
            record.put("username", username);
            record.put("serviceHost", releaseName + "." + normalizedNamespace + ".svc");
            record.put("servicePort", defaultPortForEngine(engine));
            record.put("version", version);
            record.put("profile", asString(databaseMap.get("profile")));
            record.put("externalAccess", externalHost != null);
            record.put("externalHost", externalHost);
            record.put("externalPort", externalPort);
            record.put("createdAt", Instant.now().toString());
            record.put("gitopsRepo", gitOpsRepositoryPort.getSingleDbRepoUrl());
            record.put("gitopsPath", gitopsPath);
            record.put("applicationPath", applicationPath);
            record.put("gitopsCommitSha", commitSha);
            record.put("status", "PROVISIONING");

            registry.save(new Entry(Kind.SINGLE, asString(payload.get("deploymentId")), targetClusterName,
                    normalizedNamespace, releaseName, record));
            return record;
        } finally {
            portsInCreation.remove(targetClusterName + ":" + externalPort);
        }
    }

    @Override
    public Optional<Map<String, Object>> findSingleDatabase(String deploymentId) {
        return registry.findByDeploymentId(deploymentId)
                .filter(entry -> entry.kind() == Kind.SINGLE)
                .map(Entry::details);
    }

    @Override
    public PublicPorts findPublicPorts(String targetClusterName) {
        long used = registry.findAllOnCluster(requireTargetCluster(targetClusterName)).stream()
                .map(entry -> entry.details().get("externalPort"))
                .filter(port -> port instanceof Number number
                        && number.intValue() >= FIRST_OWN_PORT && number.intValue() <= LAST_OWN_PORT)
                .distinct()
                .count();
        return new PublicPorts(FIRST_OWN_PORT, LAST_OWN_PORT, LAST_OWN_PORT - FIRST_OWN_PORT + 1 - (int) used);
    }

    /** Port 443 where the database can share it, otherwise the first port no other database on this cluster has. */
    private int takePublicPort(String engine, String targetClusterName) {
        if (SHARED_PORT_ENGINES.contains(engine)) {
            return SHARED_PORT;
        }
        for (int port = FIRST_OWN_PORT; port <= LAST_OWN_PORT; port++) {
            if (!portsInCreation.add(targetClusterName + ":" + port)) {
                continue;
            }
            // Asked only now: whoever had the port in creation before is registered by the time it is given back.
            int candidate = port;
            if (registry.findAllOnCluster(targetClusterName).stream().noneMatch(entry ->
                    entry.details().get("externalPort") instanceof Number used && used.intValue() == candidate)) {
                return port;
            }
            portsInCreation.remove(targetClusterName + ":" + port);
        }
        throw new IllegalArgumentException("This cluster has no free port for another public database. Delete one that is not needed.");
    }

    /**
     * The address under which everybody can reach the database, so only a strong password may protect it.
     *
     * @param label holds the name, what it is ("db" or "cluster") and the namespace, so that an app, a database
     *              and a cluster with the same name get different addresses
     */
    private static String publicHost(String label, String domain, String username, String password) {
        if (!username.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException("Use only letters, numbers, dots, hyphens and underscores in the username.");
        }
        requirePublicPassword(username, password);
        if (label.length() > 63) {
            throw new IllegalArgumentException("This name is too long for an internet address. Use a shorter name.");
        }
        return label + "." + domain;
    }

    static void requirePublicPassword(String username, String password) {
        if (password.length() < 12 || !password.matches("(?s)(?=.*[a-z])(?=.*[A-Z])(?=.*[0-9]).*")
                || password.toLowerCase(Locale.ROOT).contains(username.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(
                    "A database on the internet needs a password with at least 12 characters, upper and lower case letters and a number, without the username in it.");
        }
    }

    @Override
    public Map<String, Object> deleteDatabaseDeployment(
            String deploymentId,
            String namespace,
            String releaseName,
            String engine,
            String targetClusterNameOverride
    ) {
        Optional<Entry> known = registry.findByDeploymentId(deploymentId);
        if (known.isPresent()) {
            return deleteEntry(known.get());
        }

        // Deployed before databases were registered, so look for its file. The namespace must match:
        // another workspace may have a database with the same name.
        String targetClusterName = normalizeAgentClusterName(targetClusterNameOverride);
        String normalizedRelease = sanitizeSlug(releaseName, "db-single");
        String normalizedNamespace = sanitizeSlug(namespace, "default");
        String singleDbRepo = gitOpsRepositoryPort.getSingleDbRepoUrl();
        String pathStart = "db-single/clusters/" + (targetClusterName != null ? targetClusterName + "/" : "");
        String pathEnd = String.format("/%s/%s/%s/values.yaml",
                normalizedNamespace, DatabaseValuesRenderer.chartFor(engine), normalizedRelease);
        List<String> matches = gitOpsRepositoryPort.listFiles(singleDbRepo).stream()
                .filter(path -> path.startsWith(pathStart) && path.endsWith(pathEnd))
                .toList();
        if (matches.size() > 1) {
            throw new IllegalStateException("'" + normalizedRelease + "' runs on more than one cluster: " + matches);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("releaseName", normalizedRelease);
        result.put("namespace", normalizedNamespace);
        result.put("gitopsDeleted", !matches.isEmpty());
        if (!matches.isEmpty()) {
            gitOpsRepositoryPort.commitChanges(singleDbRepo, removal(matches.get(0)),
                    deleteMessage(normalizedNamespace, normalizedRelease));
            result.put("gitopsPath", matches.get(0));
            result.put("placement", new Placement(matches.get(0).split("/")[2], normalizedNamespace, normalizedRelease, null));
        }
        return result;
    }

    @Override
    public List<Map<String, Object>> listClusters(String namespace) {
        return registry.findAll(Kind.CLUSTER, sanitizeSlug(namespace, "default")).stream()
                .map(Entry::details)
                .toList();
    }

    @Override
    public Optional<Map<String, Object>> getCluster(String namespace, String clusterId) {
        return findCluster(namespace, clusterId, null).map(Entry::details);
    }

    @Override
    public Optional<Map<String, Object>> deleteClusterDatabase(String namespace, String clusterId, String targetClusterNameOverride) {
        return findCluster(namespace, clusterId, normalizeAgentClusterName(targetClusterNameOverride))
                .map(entry -> {
                    Map<String, Object> result = deleteEntry(entry);
                    result.put("deleted", true);
                    result.put("clusterId", clusterId);
                    return result;
                });
    }

    private Optional<Entry> findCluster(String namespace, String clusterId, String targetClusterName) {
        return registry.findAll(Kind.CLUSTER, sanitizeSlug(namespace, "default")).stream()
                .filter(entry -> entry.releaseName().equals(clusterId))
                .filter(entry -> targetClusterName == null || entry.targetClusterName().equals(targetClusterName))
                .findFirst();
    }

    /** Forgets the database only once its files are gone, so a failed delete can be tried again. */
    private Map<String, Object> deleteEntry(Entry entry) {
        String gitopsPath = asString(entry.details().get("gitopsPath"));
        gitOpsRepositoryPort.commitChanges(
                entry.kind() == Kind.SINGLE ? gitOpsRepositoryPort.getSingleDbRepoUrl() : gitOpsRepositoryPort.getRepoUrl(),
                removal(gitopsPath),
                deleteMessage(entry.namespace(), entry.releaseName())
        );
        registry.delete(entry);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("releaseName", entry.releaseName());
        result.put("namespace", entry.namespace());
        result.put("gitopsDeleted", true);
        result.put("gitopsPath", gitopsPath);
        result.put("placement", new Placement(entry.targetClusterName(), entry.namespace(), entry.releaseName(),
                entry.kind() == Kind.CLUSTER ? asString(entry.details().get("engine")) : null));
        return result;
    }

    private static Map<String, String> databaseFiles(
            String valuesPath, String values, String applicationPath, DatabaseValuesRenderer.Application application
    ) {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(valuesPath, values);
        files.put(applicationPath, DatabaseValuesRenderer.renderApplication(application));
        return files;
    }

    private static Map<String, String> removal(String valuesPath) {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(valuesPath, null);
        files.put(applicationPathFor(valuesPath), null);
        return files;
    }

    /** db-single/clusters/a/b/c/values.yaml becomes apps/databases/a/b/c.yaml, below the folder the root application syncs. */
    private static String applicationPathFor(String valuesPath) {
        return "apps/databases/" + valuesPath
                .replaceFirst("^db-(single|cluster)/clusters/", "")
                .replaceFirst("/values\\.yaml$", ".yaml");
    }

    /** All databases on a cluster share one namespace, so the path hash keeps equal names apart. */
    private static String applicationName(String valuesPath, String namespace, String releaseName) {
        String readable = namespace + "-" + releaseName;
        if (readable.length() > 44) {
            readable = readable.substring(0, 44).replaceAll("-+$", "");
        }
        String hash = UUID.nameUUIDFromBytes(valuesPath.getBytes(StandardCharsets.UTF_8)).toString().substring(0, 8);
        return readable + "-" + hash;
    }

    private static String deleteMessage(String namespace, String releaseName) {
        return String.format("chore(dbaas): delete database %s/%s", namespace, releaseName);
    }

    private String requireTargetCluster(String... candidates) {
        String targetClusterName = normalizeAgentClusterName(firstNonBlank(candidates));
        if (targetClusterName == null) {
            throw new IllegalArgumentException("Choose the cluster this database should run on.");
        }
        return targetClusterName;
    }

    /** Writing over an existing file would change the stored password but not the running database's. */
    private void requireNewDatabase(Kind kind, String targetClusterName, String namespace, String releaseName) {
        boolean taken = registry.findAll(kind, namespace).stream()
                .anyMatch(entry -> entry.targetClusterName().equals(targetClusterName) && entry.releaseName().equals(releaseName));
        if (taken) {
            throw new DatabaseAlreadyExistsException(namespace, releaseName);
        }
    }

    private String clusterPassword(String engine, Map<String, Object> payload, Map<String, Object> databaseMap) {
        Map<String, Object> secrets = asMap(payload.get("secrets"));
        String key = switch (engine) {
            case "MYSQL" -> "mysqlPassword";
            case "MONGODB" -> "mongoPassword";
            case "REDIS" -> "redisPassword";
            case "CASSANDRA" -> "cassandraPassword";
            default -> "pgPassword";
        };
        String fromSecrets = rawString(secrets.get(key));
        return fromSecrets != null ? fromSecrets : rawString(databaseMap.get("password"));
    }

    static String resolvePassword(String engine, String requested) {
        if (requested == null) {
            return DatabaseValuesRenderer.randomPassword();
        }
        if (engine.equals("REDIS") && requested.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("A Redis password cannot contain spaces.");
        }
        return requested;
    }

    /** What SQL Server and Oracle refuse would only show up as a database that never becomes ready. */
    static void requireValidLogin(String engine, String databaseName, String username, String password) {
        // The MySQL image puts it into its SQL as it is, and then creates no user.
        if (engine.equals("MYSQL") && password.matches("(?s).*['\\\\].*")) {
            throw new IllegalArgumentException("A MySQL password cannot contain ' or \\.");
        }
        if (!engine.equals("SQLSERVER") && !engine.equals("ORACLE")) {
            return;
        }
        if (!databaseName.matches("[A-Za-z][A-Za-z0-9_]{0,29}") || !username.matches("[A-Za-z][A-Za-z0-9_]{0,29}")) {
            throw new IllegalArgumentException(
                    "Start the database name and the username with a letter, and use only letters, numbers and underscores, 30 at most.");
        }
        if (RESERVED_LOGINS.contains(username.toUpperCase(Locale.ROOT)) || RESERVED_DATABASES.contains(databaseName.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("The database uses this name itself. Choose another database name or username.");
        }
        if (engine.equals("ORACLE")) {
            if (!password.matches("[A-Za-z0-9_.#+-]{8,30}")) {
                throw new IllegalArgumentException("Use 8 to 30 letters, numbers or _ . # + - in an Oracle password.");
            }
            return;
        }
        long kinds = java.util.stream.Stream.of("[A-Z]", "[a-z]", "[0-9]", "[^A-Za-z0-9]")
                .filter(kind -> java.util.regex.Pattern.compile(kind).matcher(password).find()).count();
        if (password.length() < 8 || kinds < 3 || password.toLowerCase(Locale.ROOT).contains(username.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException(
                    "SQL Server needs a password with at least 8 characters and three of these: upper case, lower case, number, symbol. It must not contain the username.");
        }
    }

    /** The services the operators create, as routed by the chart's traefik-ingressroutetcp.yaml. */
    private String clusterServiceName(String engine, String releaseName) {
        return releaseName + switch (engine) {
            case "MYSQL" -> "-mysql-haproxy";
            case "MONGODB" -> "-mongodb-rs0";
            case "REDIS" -> "-redis-leader";
            case "CASSANDRA" -> "-cassandra-dc1-service";
            default -> "-postgresql-rw";
        };
    }

    private String normalizeAgentClusterName(String raw) {
        if (!StringUtils.hasText(raw)) return null;
        String trimmed = raw.trim();
        String name = trimmed.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
                ? "cluster-" + trimmed
                : trimmed;
        // It becomes a folder name in the GitOps repository.
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9.-]*")) {
            throw new IllegalArgumentException("Invalid target cluster name.");
        }
        return name;
    }

    private int defaultPortForEngine(String engine) {
        return switch (engine) {
            case "MYSQL" -> 3306;
            case "MONGODB" -> 27017;
            case "REDIS" -> 6379;
            case "CASSANDRA" -> 9042;
            case "SQLSERVER" -> 1433;
            case "ORACLE" -> 1521;
            default -> 5432;
        };
    }

    private String sanitizeSlug(String value, String fallback) {
        if (!StringUtils.hasText(value)) return fallback;
        String slug = value.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("^-+", "")
                .replaceAll("-+$", "");
        return slug.isEmpty() ? fallback : slug;
    }

    private String shortSha(String sha) {
        return (sha != null && sha.length() >= 7) ? sha.substring(0, 7) : (sha != null ? sha : "");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }

    private String asString(Object value) {
        return value instanceof String s && !s.isBlank() ? s.trim() : null;
    }

    /** For passwords, where surrounding spaces count. */
    private String rawString(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private int asInt(Object value, int fallback) {
        if (value instanceof Number n) return n.intValue();
        if (value instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private boolean asBoolean(Object value, boolean fallback) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) return Boolean.parseBoolean(s.trim());
        return fallback;
    }

    private String firstNonBlank(String... values) {
        for (String v : values) {
            if (StringUtils.hasText(v)) return v.trim();
        }
        return null;
    }

    private String resolveClusterDomain(String targetClusterName, String baseDomain) {
        String domain = StringUtils.hasText(baseDomain) ? baseDomain.trim() : "seang.shop";
        if (targetClusterName.startsWith("cluster-") && !domain.toLowerCase(Locale.ROOT).startsWith("c-")) {
            String rawId = targetClusterName.substring("cluster-".length()).replace("-", "");
            if (rawId.length() >= 8) {
                return "c-" + rawId.substring(0, 8) + "." + domain;
            }
        }
        return domain;
    }
}

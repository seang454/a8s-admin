package co.istad.dbaas.service;

import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import co.istad.dbaas.service.port.output.GitOpsRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Application Service implementing GitOpsDbClusterUseCase.
 * Renders Helm values.yaml aligned with a8s-blueprints and delegates Git commits to GitOpsRepositoryPort.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GitOpsDbClusterServiceImpl implements GitOpsDbClusterUseCase {

    private final GitOpsRepositoryPort gitOpsRepositoryPort;

    // namespace -> (clusterId -> cluster metadata)
    private final Map<String, Map<String, Map<String, Object>>> registry = new ConcurrentHashMap<>();

    @Override
    public Map<String, Object> deployClusterDatabase(String namespace, Map<String, Object> payload) {
        String normalizedNamespace = sanitizeSlug(namespace, "default");
        Map<String, Object> clusterMap = asMap(payload.get("cluster"));
        Map<String, Object> platformConfig = asMap(clusterMap.get("platformConfig"));
        Map<String, Object> databaseMap = asMap(payload.get("database"));
        Map<String, Object> secretsMap = asMap(payload.get("secrets"));

        String rawName = firstNonBlank(
                asString(clusterMap.get("name")),
                asString(payload.get("releaseName")),
                "db-cluster"
        );
        String releaseName = sanitizeSlug(
                firstNonBlank(asString(payload.get("releaseName")), rawName),
                "db-cluster"
        );
        String targetClusterName = normalizeAgentClusterName(
                firstNonBlank(
                        asString(platformConfig.get("targetClusterName")),
                        asString(payload.get("targetClusterName")),
                        asString(payload.get("targetClusterId"))
                )
        );
        if (!StringUtils.hasText(targetClusterName)) {
            throw new IllegalArgumentException(
                    "targetClusterName (e.g. cluster-<uuid>) is required to route via argocd-agent.");
        }

        String engine = firstNonBlank(asString(databaseMap.get("engine")), "POSTGRESQL").toUpperCase(Locale.ROOT);
        int instances = asInt(databaseMap.get("instances"), 3);
        String storageSize = firstNonBlank(asString(databaseMap.get("storageSize")), "10Gi");
        String storageClass = firstNonBlank(asString(databaseMap.get("storageClass")), "longhorn");
        String databaseName = firstNonBlank(asString(databaseMap.get("databaseName")), "appdb");
        String username = firstNonBlank(asString(databaseMap.get("username")), "appuser");

        Map<String, Object> resourceMap = asMap(databaseMap.get("resource"));
        String cpuRequest = firstNonBlank(asString(resourceMap.get("cpuRequest")), "250m");
        String cpuLimit = firstNonBlank(asString(resourceMap.get("cpuLimit")), "1500m");
        String memRequest = firstNonBlank(asString(resourceMap.get("memRequest")), "512Mi");
        String memLimit = firstNonBlank(asString(resourceMap.get("memLimit")), "2Gi");

        Map<String, Object> backupMap = asMap(databaseMap.get("backup"));
        boolean backupEnabled = asBoolean(backupMap.get("enabled"), false);

        boolean externalAccess = asBoolean(
                payload.get("externalAccess") != null ? payload.get("externalAccess") : databaseMap.get("externalAccess"),
                false
        );
        String baseDomain = firstNonBlank(
                asString(platformConfig.get("platformDomain")),
                asString(payload.get("platformDomain")),
                "seang.shop"
        );
        String clusterDomain = resolveClusterDomain(targetClusterName, baseDomain);
        String externalHost = externalAccess && StringUtils.hasText(clusterDomain)
                ? releaseName + "." + clusterDomain
                : "";
        int defaultPort = defaultPortForEngine(engine);
        int requestedNodePort = asInt(
                payload.get("nodePort") != null ? payload.get("nodePort") : databaseMap.get("nodePort"),
                0
        );
        int externalPort = externalAccess
                ? (requestedNodePort >= 30000 && requestedNodePort <= 32767
                    ? requestedNodePort
                    : deterministicNodePort(normalizedNamespace + "/" + releaseName))
                : defaultPort;

        String valuesYaml = renderValuesYaml(
                engine, releaseName, instances, storageSize, storageClass,
                databaseName, username, cpuRequest, cpuLimit, memRequest, memLimit,
                backupEnabled, externalAccess, externalHost, externalPort,
                databaseMap, secretsMap
        );

        String gitopsPath = String.format(
                "db-cluster/clusters/%s/%s/%s/values.yaml",
                targetClusterName, normalizedNamespace, releaseName
        );

        String commitSha = gitOpsRepositoryPort.commitFile(
                gitopsPath,
                valuesYaml,
                String.format("feat(dbaas): deploy %s cluster %s/%s on %s",
                        engine.toLowerCase(Locale.ROOT), normalizedNamespace, releaseName, targetClusterName)
        );

        String clusterId = releaseName;
        String internalHost = releaseName + "." + normalizedNamespace + ".svc.cluster.local";

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("clusterId", clusterId);
        record.put("name", rawName);
        record.put("releaseName", releaseName);
        record.put("namespace", normalizedNamespace);
        record.put("targetClusterName", targetClusterName);
        record.put("engine", engine);
        record.put("status", "SYNCING");
        record.put("successful", true);
        record.put("statusMessage",
                "Committed GitOps values to " + gitopsPath + " (commit " + shortSha(commitSha)
                        + "). Central Argo CD ApplicationSet will sync to " + targetClusterName + ".");
        record.put("readyPods", 0);
        record.put("totalPods", instances);
        record.put("servicePort", defaultPort);
        record.put("internalHost", internalHost);
        record.put("externalAccess", externalAccess);
        record.put("externalHost", externalHost);
        record.put("externalPort", externalAccess ? externalPort : null);
        record.put("gitopsRepo", gitOpsRepositoryPort.getRepoUrl());
        record.put("gitopsBranch", gitOpsRepositoryPort.getDefaultRevision());
        record.put("gitopsPath", gitopsPath);
        record.put("gitopsCommitSha", commitSha);
        record.put("blueprintsRepo", gitOpsRepositoryPort.getBlueprintsRepoUrl());
        record.put("blueprintsChartPath", gitOpsRepositoryPort.getHaDbChartPath());
        record.put("createdAt", Instant.now().toString());
        Map<String, Object> dbSummary = new LinkedHashMap<>();
        dbSummary.put("engine", engine);
        dbSummary.put("instances", instances);
        dbSummary.put("storageSize", storageSize);
        dbSummary.put("storageClass", storageClass);
        dbSummary.put("databaseName", databaseName);
        dbSummary.put("username", username);
        dbSummary.put("port", defaultPort);
        dbSummary.put("internalHost", internalHost);
        dbSummary.put("externalAccess", externalAccess);
        dbSummary.put("externalHost", externalHost);
        dbSummary.put("externalPort", externalAccess ? externalPort : null);
        record.put("database", dbSummary);

        registry.computeIfAbsent(normalizedNamespace, k -> new ConcurrentHashMap<>())
                .put(clusterId, record);

        return record;
    }

    @Override
    public List<Map<String, Object>> listClusters(String namespace) {
        String normalizedNamespace = sanitizeSlug(namespace, "default");
        Map<String, Map<String, Object>> nsClusters = registry.get(normalizedNamespace);
        if (nsClusters == null || nsClusters.isEmpty()) {
            return List.of();
        }
        return new ArrayList<>(nsClusters.values());
    }

    @Override
    public Optional<Map<String, Object>> getCluster(String namespace, String clusterId) {
        String normalizedNamespace = sanitizeSlug(namespace, "default");
        Map<String, Map<String, Object>> nsClusters = registry.get(normalizedNamespace);
        if (nsClusters == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(nsClusters.get(clusterId));
    }

    @Override
    public Map<String, Object> deleteClusterDatabase(String namespace, String clusterId, String targetClusterNameOverride) {
        String normalizedNamespace = sanitizeSlug(namespace, "default");
        Map<String, Map<String, Object>> nsClusters = registry.get(normalizedNamespace);
        Map<String, Object> existing = nsClusters != null ? nsClusters.get(clusterId) : null;

        String releaseName = existing != null ? asString(existing.get("releaseName")) : sanitizeSlug(clusterId, clusterId);
        String targetClusterName = firstNonBlank(
                normalizeAgentClusterName(targetClusterNameOverride),
                existing != null ? asString(existing.get("targetClusterName")) : null
        );

        String gitopsPath = existing != null && StringUtils.hasText(asString(existing.get("gitopsPath")))
                ? asString(existing.get("gitopsPath"))
                : (StringUtils.hasText(targetClusterName)
                    ? String.format("db-cluster/clusters/%s/%s/%s/values.yaml",
                        targetClusterName, normalizedNamespace, releaseName)
                    : null);

        if (StringUtils.hasText(gitopsPath)) {
            gitOpsRepositoryPort.deleteFile(
                    gitopsPath,
                    String.format("chore(dbaas): remove %s/%s from %s", normalizedNamespace, releaseName, targetClusterName)
            );
        }

        if (nsClusters != null) {
            nsClusters.remove(clusterId);
        }

        return Map.of(
                "deleted", true,
                "clusterId", clusterId,
                "namespace", normalizedNamespace,
                "gitopsPath", gitopsPath != null ? gitopsPath : ""
        );
    }

    private String renderValuesYaml(
            String engine, String releaseName, int instances, String storageSize, String storageClass,
            String databaseName, String username, String cpuRequest, String cpuLimit,
            String memRequest, String memLimit, boolean backupEnabled,
            boolean externalAccess, String externalHost, int externalPort,
            Map<String, Object> databaseMap, Map<String, Object> secretsMap
    ) {
        StringBuilder yaml = new StringBuilder();
        yaml.append("# Auto-generated by A8S DBaaS GitOps Publisher\n");
        yaml.append("ingress:\n");
        yaml.append("  className: traefik\n\n");
        yaml.append("externalAccess:\n");
        yaml.append("  enabled: ").append(externalAccess).append("\n");
        if (externalAccess) {
            yaml.append("  serviceType: NodePort\n");
            yaml.append("  nodePort: ").append(externalPort).append("\n");
            yaml.append("  host: \"").append(externalHost).append("\"\n");
        }
        yaml.append("\nexternalTcpProxy:\n");
        yaml.append("  enabled: ").append(externalAccess).append("\n");
        if (externalAccess) {
            yaml.append("  host: \"").append(externalHost).append("\"\n");
            yaml.append("  nodePort: ").append(externalPort).append("\n");
        }
        yaml.append("\n");

        switch (engine) {
            case "POSTGRESQL" -> {
                Map<String, Object> pg = asMap(databaseMap.get("postgresql"));
                boolean walEnabled = asBoolean(pg.get("walEnabled"), false);
                String password = firstNonBlank(asString(secretsMap.get("pgPassword")), "");
                yaml.append("postgresql:\n");
                yaml.append("  enabled: true\n");
                yaml.append("  tls:\n");
                yaml.append("    enabled: false\n");
                if (StringUtils.hasText(password)) {
                    yaml.append("  credentials:\n");
                    yaml.append("    admin: ").append(quoteYaml(password)).append("\n");
                }
                yaml.append("  cluster:\n");
                yaml.append("    instances: ").append(instances).append("\n");
                yaml.append("    bootstrap:\n");
                yaml.append("      database: ").append(quoteYaml(databaseName)).append("\n");
                yaml.append("      owner: ").append(quoteYaml(username)).append("\n");
                appendResourcesAndStorage(yaml, cpuRequest, cpuLimit, memRequest, memLimit, storageSize, storageClass);
                yaml.append("    wal:\n");
                yaml.append("      enabled: ").append(walEnabled).append("\n");
                yaml.append("  backup:\n");
                yaml.append("    enabled: ").append(backupEnabled).append("\n");
            }
            case "MYSQL" -> {
                Map<String, Object> mysql = asMap(databaseMap.get("mysql"));
                int haproxySize = asInt(mysql.get("haproxySize"), 2);
                yaml.append("mysql:\n");
                yaml.append("  enabled: true\n");
                yaml.append("  cluster:\n");
                yaml.append("    instances: ").append(instances).append("\n");
                yaml.append("    haproxySize: ").append(haproxySize).append("\n");
                appendResourcesAndStorage(yaml, cpuRequest, cpuLimit, memRequest, memLimit, storageSize, storageClass);
                yaml.append("  backup:\n");
                yaml.append("    enabled: ").append(backupEnabled).append("\n");
            }
            case "MONGODB" -> {
                yaml.append("mongodb:\n");
                yaml.append("  enabled: true\n");
                yaml.append("  cluster:\n");
                yaml.append("    instances: ").append(instances).append("\n");
                appendResourcesAndStorage(yaml, cpuRequest, cpuLimit, memRequest, memLimit, storageSize, storageClass);
                yaml.append("  backup:\n");
                yaml.append("    enabled: ").append(backupEnabled).append("\n");
            }
            case "REDIS" -> {
                yaml.append("redis:\n");
                yaml.append("  enabled: true\n");
                yaml.append("  cluster:\n");
                yaml.append("    instances: ").append(instances).append("\n");
                appendResourcesAndStorage(yaml, cpuRequest, cpuLimit, memRequest, memLimit, storageSize, storageClass);
            }
            case "CASSANDRA" -> {
                yaml.append("cassandra:\n");
                yaml.append("  enabled: true\n");
                yaml.append("  cluster:\n");
                yaml.append("    name: ").append(quoteYaml(releaseName)).append("\n");
                yaml.append("    instances: ").append(instances).append("\n");
                appendResourcesAndStorage(yaml, cpuRequest, cpuLimit, memRequest, memLimit, storageSize, storageClass);
            }
            default -> throw new IllegalArgumentException("Unsupported database cluster engine: " + engine);
        }

        return yaml.toString();
    }

    private void appendResourcesAndStorage(
            StringBuilder yaml, String cpuRequest, String cpuLimit,
            String memRequest, String memLimit, String storageSize, String storageClass
    ) {
        yaml.append("    resources:\n");
        yaml.append("      requests:\n");
        yaml.append("        cpu: ").append(quoteYaml(cpuRequest)).append("\n");
        yaml.append("        memory: ").append(quoteYaml(memRequest)).append("\n");
        yaml.append("      limits:\n");
        yaml.append("        cpu: ").append(quoteYaml(cpuLimit)).append("\n");
        yaml.append("        memory: ").append(quoteYaml(memLimit)).append("\n");
        yaml.append("  storage:\n");
        yaml.append("    size: ").append(quoteYaml(storageSize)).append("\n");
        yaml.append("    storageClass: ").append(quoteYaml(storageClass)).append("\n");
    }

    private String normalizeAgentClusterName(String raw) {
        if (!StringUtils.hasText(raw)) return null;
        String trimmed = raw.trim();
        if (trimmed.startsWith("cluster-")) return trimmed;
        if (trimmed.matches("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")) {
            return "cluster-" + trimmed;
        }
        return trimmed;
    }

    private int defaultPortForEngine(String engine) {
        return switch (engine) {
            case "POSTGRESQL" -> 5432;
            case "MYSQL" -> 3306;
            case "MONGODB" -> 27017;
            case "REDIS" -> 6379;
            case "CASSANDRA" -> 9042;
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

    private String quoteYaml(String value) {
        if (value == null) return "\"\"";
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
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
        if (StringUtils.hasText(targetClusterName)
                && targetClusterName.startsWith("cluster-")
                && !domain.toLowerCase(Locale.ROOT).startsWith("c-")) {
            String rawId = targetClusterName.substring("cluster-".length()).replace("-", "");
            if (rawId.length() >= 8) {
                return "c-" + rawId.substring(0, 8) + "." + domain;
            }
        }
        return domain;
    }

    private int deterministicNodePort(String key) {
        int hash = Math.abs(key.hashCode());
        return 30100 + (hash % 2500);
    }
}

package co.istad.workspace.application.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a single-app project is deployed with, apart from what the project itself records.
 *
 * @param targetClusterId null when not known, blank for the platform's default cluster
 */
public record ProjectDeploySettings(
        String targetClusterId,
        String platformDomain,
        String rootDirectory,
        Boolean enableSonarQubeScan,
        Boolean enableTrivyScan,
        Boolean uploadDefectDojo,
        List<EnvVar> envVars
) {
    public static final ProjectDeploySettings UNKNOWN =
            new ProjectDeploySettings(null, null, null, null, null, null, List.of());

    public record EnvVar(String name, String value, Boolean secret) {
        public EnvVar {
            name = name == null ? "" : name.trim();
            value = value == null ? "" : value;
            // Kubernetes cannot hold an empty secret, and there is nothing to hide in one.
            secret = Boolean.TRUE.equals(secret) && !value.isBlank();
        }
    }

    public ProjectDeploySettings {
        envVars = envVars == null ? List.of() : List.copyOf(envVars);
    }

    public ProjectDeploySettings withEnvVars(List<EnvVar> newEnvVars) {
        return new ProjectDeploySettings(targetClusterId, platformDomain, rootDirectory,
                enableSonarQubeScan, enableTrivyScan, uploadDefectDojo, newEnvVars);
    }

    public ProjectDeploySettings withTargetClusterId(String newTargetClusterId) {
        return new ProjectDeploySettings(newTargetClusterId, platformDomain, rootDirectory,
                enableSonarQubeScan, enableTrivyScan, uploadDefectDojo, envVars);
    }

    /** Both lists together. A name in both keeps its place and takes the newer value. */
    public static List<EnvVar> merge(List<EnvVar> older, List<EnvVar> newer) {
        Map<String, EnvVar> byName = new LinkedHashMap<>();
        older.forEach(entry -> byName.put(entry.name(), entry));
        newer.forEach(entry -> byName.put(entry.name(), entry));
        return new ArrayList<>(byName.values());
    }
}

package co.istad.dbaas.application.dto;

import co.istad.dbaas.application.service.DatabaseRuntimeService.Runtime;
import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fields that A8S does not know are null, so that nobody mistakes a guess for a fact.
 *
 * @param publicReady whether the public address was seen working; null when it has none or was not tried
 */
public record DatabaseDeploymentResponse(
        UUID id,
        UUID workspaceId,
        String name,
        String engine,
        String version,
        String topology,
        String status,
        String storageSize,
        String statusMessage,
        String statusReason,
        String releaseName,
        String namespace,
        String targetClusterName,
        String databaseName,
        String username,
        String serviceHost,
        Integer servicePort,
        List<String> publicHostnames,
        Integer publicPort,
        Boolean publicReady,
        String createdAt,
        String profile,
        boolean networkPolicyEnabled,
        String alias,
        String operatorNote,
        boolean maintenanceMode,
        boolean protectFromDelete
) {
    /** @param details what was saved when it was deployed; empty when nothing was */
    public static DatabaseDeploymentResponse from(
            DatabaseDeploymentAggregate aggregate, Map<String, Object> details, Runtime runtime, Boolean publicReady
    ) {
        String publicHost = text(details, "externalHost");
        return new DatabaseDeploymentResponse(
                aggregate.getId(),
                aggregate.getWorkspaceId(),
                aggregate.getName(),
                aggregate.getEngine() != null ? aggregate.getEngine().name() : null,
                details.get("version") == null ? aggregate.getEngineVersion() : text(details, "version"),
                aggregate.getTopology() != null ? aggregate.getTopology().name() : null,
                runtime.state().name(),
                aggregate.getStorageSize(),
                runtime.message(),
                runtime.reason(),
                text(details, "releaseName"),
                text(details, "namespace"),
                text(details, "targetClusterName"),
                text(details, "databaseName"),
                text(details, "username"),
                text(details, "serviceHost"),
                number(details, "servicePort"),
                publicHost == null ? List.of() : List.of(publicHost),
                number(details, "externalPort"),
                publicReady,
                text(details, "createdAt"),
                text(details, "profile"),
                Boolean.TRUE.equals(details.get("networkPolicyEnabled")),
                text(details, "alias"),
                text(details, "operatorNote"),
                Boolean.TRUE.equals(details.get("maintenanceMode")),
                Boolean.TRUE.equals(details.get("protectFromDelete"))
        );
    }

    private static String text(Map<String, Object> details, String key) {
        return details.get(key) == null ? null : details.get(key).toString();
    }

    private static Integer number(Map<String, Object> details, String key) {
        return details.get(key) instanceof Number number ? number.intValue() : null;
    }
}

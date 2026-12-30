package co.istad.backup.domain;

import java.util.UUID;

/**
 * A database and where it runs.
 *
 * @param permit lets A8S work on this database while its owner is away; null until it was asked for
 */
public record DatabaseTarget(
        UUID databaseId, UUID workspaceId, String name, String engine, UUID clusterId, String namespace, String pod, String permit
) {
    public DatabaseTarget withPermit(String newPermit) {
        return new DatabaseTarget(databaseId, workspaceId, name, engine, clusterId, namespace, pod, newPermit);
    }
}

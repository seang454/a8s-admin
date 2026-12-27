package co.istad.dbaas.service.port.input;

import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
import co.istad.dbaas.domain.enums.DatabaseEngine;
import co.istad.dbaas.domain.enums.DatabaseTopology;
import co.istad.dbaas.domain.enums.ResourceProfile;

import java.util.UUID;

public interface DeployDatabaseUseCase {
    DatabaseDeploymentAggregate deployDatabase(DeployDatabaseCommand command);

    void deleteDatabase(UUID id);

    record DeployDatabaseCommand(
            UUID workspaceId,
            String name,
            DatabaseEngine engine,
            String version,
            DatabaseTopology topology,
            ResourceProfile profile,
            String storageSize,
            boolean skipDirectK8sProvisioning
    ) {
        public DeployDatabaseCommand(
                UUID workspaceId,
                String name,
                DatabaseEngine engine,
                String version,
                DatabaseTopology topology,
                ResourceProfile profile,
                String storageSize
        ) {
            this(workspaceId, name, engine, version, topology, profile, storageSize, false);
        }
    }
}

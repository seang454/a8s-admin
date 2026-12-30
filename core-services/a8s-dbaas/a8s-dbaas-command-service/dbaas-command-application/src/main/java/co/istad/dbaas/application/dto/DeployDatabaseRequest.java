package co.istad.dbaas.application.dto;

import co.istad.dbaas.domain.enums.DatabaseEngine;
import co.istad.dbaas.domain.enums.DatabaseTopology;
import co.istad.dbaas.domain.enums.ResourceProfile;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record DeployDatabaseRequest(
        @NotNull(message = "Workspace ID is required")
        UUID workspaceId,

        @NotBlank(message = "Database name is required")
        String name,

        @NotNull(message = "Database engine is required")
        DatabaseEngine engine,

        @NotBlank(message = "Database version is required")
        String version,

        @NotNull(message = "Database topology is required")
        DatabaseTopology topology,

        @NotNull(message = "Resource profile is required")
        ResourceProfile profile,

        @NotBlank(message = "Storage size is required")
        String storageSize,

        String targetClusterId,

        String targetClusterName,

        String workspaceNamespace,

        String databaseName,

        String username,

        String password,

        /** Whether the database gets a public address; null means no. */
        Boolean externalAccess
) {}

package co.istad.cluster.application.dto;

import co.istad.cluster.domain.enums.ClusterEnvironment;
import co.istad.cluster.domain.enums.ClusterProvider;
import co.istad.cluster.domain.enums.StorageProvider;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record CreateClusterRequest(
        @NotNull(message = "Workspace ID is required")
        UUID workspaceId,

        @NotBlank(message = "Cluster name is required")
        String name,

        @NotNull(message = "Cluster provider is required")
        ClusterProvider provider,

        @NotNull(message = "Cluster environment is required")
        ClusterEnvironment environment,

        @NotBlank(message = "API server endpoint is required")
        String apiServerEndpoint,

        String kubeconfigEncrypted,
        String defaultIngressDomain,
        StorageProvider storageProvider,
        String spokeMetricsMode,
        String metricsHost,
        Integer metricsPort,
        String planTierTag
) {}

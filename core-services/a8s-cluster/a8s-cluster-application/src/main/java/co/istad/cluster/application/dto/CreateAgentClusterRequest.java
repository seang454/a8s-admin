package co.istad.cluster.application.dto;

import co.istad.cluster.domain.enums.ClusterEnvironment;
import co.istad.cluster.domain.enums.ClusterProvider;
import co.istad.cluster.domain.enums.StorageProvider;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record CreateAgentClusterRequest(
        @NotNull(message = "Workspace ID is required")
        UUID workspaceId,

        @NotBlank(message = "Cluster name is required")
        String name,

        ClusterProvider provider,
        ClusterEnvironment environment,
        String defaultIngressDomain,
        StorageProvider storageProvider,
        String spokeMetricsMode,
        String metricsHost,
        Integer metricsPort,
        String planTierTag,
        Boolean autoBootstrap
) {}

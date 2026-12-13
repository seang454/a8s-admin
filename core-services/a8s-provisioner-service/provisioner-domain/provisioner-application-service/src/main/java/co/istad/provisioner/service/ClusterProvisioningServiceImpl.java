package co.istad.provisioner.service;

import co.istad.provisioner.domain.enums.BillingCycle;
import co.istad.provisioner.domain.enums.ClusterEngine;
import co.istad.provisioner.domain.enums.DriverType;
import co.istad.provisioner.domain.enums.ProvisionedClusterStatus;
import co.istad.provisioner.domain.enums.ProvisioningAction;
import co.istad.provisioner.domain.enums.ProvisioningJobStatus;
import co.istad.provisioner.domain.enums.SecurityProfile;
import co.istad.provisioner.domain.enums.TopologyMode;
import co.istad.provisioner.domain.model.ClusterNodePlan;
import co.istad.provisioner.domain.model.ClusterPlacementSpec;
import co.istad.provisioner.domain.model.ClusterSecurityConfig;
import co.istad.provisioner.domain.model.InfraProvider;
import co.istad.provisioner.domain.model.InfraRegion;
import co.istad.provisioner.domain.model.PlacementPlanPreview;
import co.istad.provisioner.domain.model.ProvisionClusterSpec;
import co.istad.provisioner.domain.model.ProvisionedCluster;
import co.istad.provisioner.domain.model.ProvisioningExecutionResult;
import co.istad.provisioner.domain.model.ProvisioningJob;
import co.istad.provisioner.service.port.input.ClusterProvisioningUseCase;
import co.istad.provisioner.service.port.input.PlacementPlannerUseCase;
import co.istad.provisioner.service.port.output.ClusterSecretPort;
import co.istad.provisioner.service.port.output.InfrastructureProvisionerPort;
import co.istad.provisioner.service.port.output.ProvisionerRepositoryPort;
import co.istad.provisioner.service.port.output.ProvisioningEventPublisherPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class ClusterProvisioningServiceImpl implements ClusterProvisioningUseCase {

    private final ProvisionerRepositoryPort repositoryPort;
    private final List<InfrastructureProvisionerPort> provisionerDrivers;
    private final PlacementPlannerUseCase placementPlannerUseCase;

    @Autowired(required = false)
    private ProvisioningEventPublisherPort eventPublisherPort;

    @Autowired(required = false)
    private ClusterSecretPort clusterSecretPort;

    @Override
    public ProvisionedCluster requestProvision(ProvisionClusterSpec spec) {
        if (spec.sshPublicKey() != null && !spec.sshPublicKey().isBlank()) {
            String trimmedKey = spec.sshPublicKey().trim();
            if (trimmedKey.contains("\n") || trimmedKey.contains("\r") || trimmedKey.toUpperCase(java.util.Locale.ROOT).contains("PRIVATE KEY")) {
                throw new IllegalArgumentException("Invalid SSH public key: private keys or multi-line values are not allowed.");
            }
            if (!trimmedKey.matches("^(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(256|384|521)|sk-ssh-ed25519@openssh\\.com|sk-ecdsa-sha2-nistp256@openssh\\.com)\\s+[A-Za-z0-9+/]+={0,2}(\\s+.*)?$")) {
                throw new IllegalArgumentException("Invalid SSH public key format. Supported types: ssh-ed25519, ssh-rsa, ecdsa-sha2-nistp256/384/521.");
            }
        }

        PlacementPlanPreview resolvedPlan = spec.placementPlan() != null
                ? placementPlannerUseCase.buildPlacementPlan(spec.placementPlan())
                : null;

        List<ClusterPlacementSpec> effectivePlacements = (resolvedPlan != null && !resolvedPlan.placements().isEmpty())
                ? resolvedPlan.placements()
                : spec.placements();

        String primaryProviderCode = (spec.providerCode() != null && !spec.providerCode().isBlank())
                ? spec.providerCode()
                : (effectivePlacements != null && !effectivePlacements.isEmpty() ? effectivePlacements.get(0).providerCode() : null);
        String primaryRegionCode = (spec.regionCode() != null && !spec.regionCode().isBlank())
                ? spec.regionCode()
                : (effectivePlacements != null && !effectivePlacements.isEmpty() ? effectivePlacements.get(0).regionCode() : null);
        String primaryPlanCode = (spec.planCode() != null && !spec.planCode().isBlank())
                ? spec.planCode()
                : (effectivePlacements != null && !effectivePlacements.isEmpty() ? effectivePlacements.get(0).planCode() : null);

        InfraProvider provider = repositoryPort.findProviderByCode(primaryProviderCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown infra provider: " + primaryProviderCode));
        InfraRegion region = repositoryPort.findRegionByProviderAndCode(provider.getId(), primaryRegionCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown region '" + primaryRegionCode + "' for provider " + provider.getCode()));
        ClusterNodePlan plan = repositoryPort.findNodePlanByCode(primaryPlanCode)
                .orElseThrow(() -> new IllegalArgumentException("Unknown node plan: " + primaryPlanCode));

        int totalNodes = resolvedPlan != null
                ? Math.max(1, resolvedPlan.totalControlPlanes() + resolvedPlan.totalWorkers())
                : Math.max(1, spec.nodeCount());
        boolean effectiveHa = resolvedPlan != null ? resolvedPlan.totalControlPlanes() >= 3 : spec.highAvailability();
        TopologyMode effectiveTopology = resolvedPlan != null ? resolvedPlan.topologyMode() : spec.topologyMode();
        ClusterEngine effectiveEngine = resolvedPlan != null ? resolvedPlan.clusterEngine() : spec.clusterEngine();
        ClusterSecurityConfig effectiveSecurity = resolvedPlan != null ? resolvedPlan.resolvedSecurity()
                : (spec.securityConfig() != null ? spec.securityConfig()
                        : new ClusterSecurityConfig(spec.securityProfile(), null, null, null, null, null, null, null, null));

        Instant now = Instant.now();
        UUID resolvedClusterId = spec.clusterId() != null ? spec.clusterId() : UUID.randomUUID();
        String effectiveProvisionMode = (spec.provisionMode() != null && !spec.provisionMode().isBlank())
                ? spec.provisionMode().trim().toUpperCase(java.util.Locale.ROOT)
                : ((spec.agentManifestUrl() != null && !spec.agentManifestUrl().isBlank()) ? "MANAGED" : "FRESH");
        String effectiveOwnerType = "ADMIN".equalsIgnoreCase(spec.ownerType()) ? "ADMIN" : "CUSTOMER";
        boolean isAdminOwned = "ADMIN".equals(effectiveOwnerType);
        ProvisionedCluster cluster = ProvisionedCluster.builder()
                .id(UUID.randomUUID())
                .clusterId(resolvedClusterId)
                .orderId(spec.orderId())
                .workspaceId(spec.workspaceId())
                .providerId(provider.getId())
                .regionId(region.getId())
                .nodePlanId(plan.getId())
                .clusterName(spec.clusterName())
                .k8sVersion(spec.k8sVersion() != null && !spec.k8sVersion().isBlank() ? spec.k8sVersion() : "v1.34.3+k3s1")
                .topologyMode(effectiveTopology != null ? effectiveTopology.name() : TopologyMode.SINGLE.name())
                .clusterEngine(effectiveEngine != null ? effectiveEngine.name() : ClusterEngine.K3S.name())
                .securityProfile(effectiveSecurity != null && effectiveSecurity.profile() != null ? effectiveSecurity.profile().name() : SecurityProfile.PRODUCTION_HA.name())
                .provisionMode(effectiveProvisionMode)
                .ownerType(effectiveOwnerType)
                .nodeCount(totalNodes)
                .highAvailability(effectiveHa)
                .billingCycle(spec.billingCycle() != null ? spec.billingCycle() : BillingCycle.MONTHLY)
                .status(ProvisionedClusterStatus.PROVISIONING)
                .billingStatus(isAdminOwned ? "ADMIN_OWNED" : "ACTIVE")
                .paidUntil(isAdminOwned ? null : now.plusSeconds(30L * 24 * 3600))
                .tfStateWorkspace("cluster-" + resolvedClusterId)
                .createdAt(now)
                .updatedAt(now)
                .build();
        cluster = repositoryPort.saveCluster(cluster);

        Map<String, Object> inputVars = buildInputVars(
                provider, region, plan, cluster,
                spec.sshPublicKey(), spec.agentManifestUrl(),
                effectiveTopology, effectivePlacements, effectiveEngine,
                effectiveSecurity, resolvedPlan != null && resolvedPlan.wireguardRequired()
        );
        List<String> publicIpNodes = resolvedPlan != null
                ? resolvedPlan.nodes().stream()
                        .filter(PlacementPlanPreview.ResolvedNodePreview::publicIpEnabled)
                        .map(PlacementPlanPreview.ResolvedNodePreview::nodeName)
                        .toList()
                : List.of("master01");
        inputVars.put("public_ip_nodes", publicIpNodes);
        if (resolvedPlan != null && resolvedPlan.nodes() != null && !resolvedPlan.nodes().isEmpty()) {
            List<String> cpTypes = resolvedPlan.nodes().stream()
                    .filter(n -> "control_plane".equals(n.role()))
                    .map(PlacementPlanPreview.ResolvedNodePreview::instanceType)
                    .toList();
            List<String> wkTypes = resolvedPlan.nodes().stream()
                    .filter(n -> !"control_plane".equals(n.role()))
                    .map(PlacementPlanPreview.ResolvedNodePreview::instanceType)
                    .toList();
            if (!cpTypes.isEmpty()) {
                inputVars.put("control_plane_instance_types", cpTypes);
            }
            if (!wkTypes.isEmpty()) {
                inputVars.put("worker_instance_types", wkTypes);
            }
        }
        ProvisioningJob job = repositoryPort.saveJob(ProvisioningJob.builder()
                .id(UUID.randomUUID())
                .provisionedClusterId(cluster.getId())
                .action(ProvisioningAction.CREATE)
                .status(ProvisioningJobStatus.RUNNING)
                .inputVars(inputVars)
                .startedAt(now)
                .build());

        ProvisionedCluster savedCluster = cluster;
        Thread.ofVirtual().name("provision-create-" + savedCluster.getClusterId()).start(() ->
                executeJob(provider, region, plan, savedCluster, job, ProvisioningAction.CREATE, inputVars)
        );
        return savedCluster;
    }

    @Override
    public ProvisionedCluster scaleCluster(UUID clusterId, int targetNodeCount) {
        ProvisionedCluster cluster = repositoryPort.findClusterByClusterId(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("Provisioned cluster not found: " + clusterId));
        InfraProvider provider = repositoryPort.findProviderById(cluster.getProviderId()).orElseThrow();
        InfraRegion region = repositoryPort.findRegionById(cluster.getRegionId()).orElseThrow();
        ClusterNodePlan plan = repositoryPort.findNodePlanById(cluster.getNodePlanId()).orElseThrow();

        cluster.setNodeCount(Math.max(1, targetNodeCount));
        cluster.setStatus(ProvisionedClusterStatus.SCALING);
        cluster.setUpdatedAt(Instant.now());
        ProvisionedCluster savedCluster = repositoryPort.saveCluster(cluster);

        Map<String, Object> inputVars = repositoryPort.findJobsByProvisionedClusterId(savedCluster.getId()).stream()
                .filter(j -> j.getAction() == ProvisioningAction.CREATE && j.getInputVars() != null && !j.getInputVars().isEmpty())
                .reduce((first, second) -> second)
                .<Map<String, Object>>map(j -> new LinkedHashMap<>(j.getInputVars()))
                .orElseGet(() -> buildInputVars(provider, region, plan, savedCluster, null, null, null, null, null, null, false));
        ProvisioningJob job = repositoryPort.saveJob(ProvisioningJob.builder()
                .id(UUID.randomUUID())
                .provisionedClusterId(savedCluster.getId())
                .action(ProvisioningAction.SCALE)
                .status(ProvisioningJobStatus.RUNNING)
                .inputVars(inputVars)
                .startedAt(Instant.now())
                .build());

        Thread.ofVirtual().name("provision-scale-" + clusterId).start(() ->
                executeJob(provider, region, plan, savedCluster, job, ProvisioningAction.SCALE, inputVars)
        );
        return savedCluster;
    }

    @Override
    public ProvisionedCluster destroyCluster(UUID clusterId) {
        ProvisionedCluster cluster = repositoryPort.findClusterByClusterId(clusterId)
                .orElseThrow(() -> new IllegalArgumentException("Provisioned cluster not found: " + clusterId));
        InfraProvider provider = repositoryPort.findProviderById(cluster.getProviderId()).orElseThrow();
        InfraRegion region = repositoryPort.findRegionById(cluster.getRegionId()).orElseThrow();
        ClusterNodePlan plan = repositoryPort.findNodePlanById(cluster.getNodePlanId()).orElseThrow();

        cluster.setStatus(ProvisionedClusterStatus.DESTROYING);
        cluster.setUpdatedAt(Instant.now());
        ProvisionedCluster savedCluster = repositoryPort.saveCluster(cluster);

        Map<String, Object> inputVars = repositoryPort.findJobsByProvisionedClusterId(savedCluster.getId()).stream()
                .filter(j -> j.getAction() == ProvisioningAction.CREATE && j.getInputVars() != null && !j.getInputVars().isEmpty())
                .reduce((first, second) -> second)
                .<Map<String, Object>>map(j -> new LinkedHashMap<>(j.getInputVars()))
                .orElseGet(() -> buildInputVars(provider, region, plan, savedCluster, null, null, null, null, null, null, false));
        ProvisioningJob job = repositoryPort.saveJob(ProvisioningJob.builder()
                .id(UUID.randomUUID())
                .provisionedClusterId(savedCluster.getId())
                .action(ProvisioningAction.DESTROY)
                .status(ProvisioningJobStatus.RUNNING)
                .inputVars(inputVars)
                .startedAt(Instant.now())
                .build());

        Thread.ofVirtual().name("provision-destroy-" + clusterId).start(() ->
                executeJob(provider, region, plan, savedCluster, job, ProvisioningAction.DESTROY, inputVars)
        );
        return savedCluster;
    }

    @Override
    public ProvisionedCluster promoteFreshClusterToManaged(UUID sourceClusterId, UUID targetClusterId) {
        ProvisionedCluster cluster = repositoryPort.findClusterByClusterId(sourceClusterId)
                .orElseThrow(() -> new IllegalArgumentException("Provisioned cluster not found: " + sourceClusterId));
        if (targetClusterId != null) {
            cluster.setClusterId(targetClusterId);
        }
        cluster.setProvisionMode("MANAGED");
        cluster.setUpdatedAt(Instant.now());
        return repositoryPort.saveCluster(cluster);
    }

    @Override
    public void purgeClusterRecord(UUID clusterId) {
        repositoryPort.findClusterByClusterId(clusterId).ifPresent(cluster -> {
            repositoryPort.deleteJobsByProvisionedClusterId(cluster.getId());
            repositoryPort.deleteClusterByClusterId(clusterId);
        });
    }

    @Override
    public Optional<ProvisionedCluster> getProvisionedCluster(UUID clusterId) {
        return repositoryPort.findClusterByClusterId(clusterId);
    }

    @Override
    public Optional<String> getDecryptedSshPrivateKey(UUID clusterId, UUID callerUserId, boolean isAdmin) {
        Optional<ProvisionedCluster> clusterOpt = repositoryPort.findClusterByClusterId(clusterId);
        if (clusterOpt.isEmpty()) {
            return Optional.empty();
        }
        ProvisionedCluster cluster = clusterOpt.get();
        if (!isAdmin && (callerUserId == null || !callerUserId.equals(cluster.getWorkspaceId()))) {
            throw new SecurityException("Access denied for cluster SSH key: " + clusterId);
        }
        String encrypted = cluster.getEncryptedSshPrivateKey();
        if (encrypted == null || encrypted.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(clusterSecretPort != null ? clusterSecretPort.decrypt(encrypted) : encrypted);
    }

    @Override
    public List<ProvisionedCluster> listProvisionedClusters() {
        return repositoryPort.findAllClusters();
    }

    @Override
    public List<ProvisionedCluster> listProvisionedClustersByWorkspace(UUID workspaceId) {
        return repositoryPort.findClustersByWorkspaceId(workspaceId);
    }

    @Override
    public List<ProvisioningJob> listJobsForCluster(UUID clusterId) {
        return repositoryPort.findClusterByClusterId(clusterId)
                .map(c -> repositoryPort.findJobsByProvisionedClusterId(c.getId()))
                .orElse(List.of());
    }

    private void executeJob(
            InfraProvider provider,
            InfraRegion region,
            ClusterNodePlan plan,
            ProvisionedCluster cluster,
            ProvisioningJob job,
            ProvisioningAction action,
            Map<String, Object> inputVars
    ) {
        try {
            InfrastructureProvisionerPort driver = resolveDriver(provider.getDriverType());
            final long[] lastFlushAt = {0L};
            final int[] lastLength = {-1};
            java.util.function.Consumer<String> liveLogSink = accumulatedLogs -> {
                if (accumulatedLogs == null) return;
                long nowMs = System.currentTimeMillis();
                if (accumulatedLogs.length() == lastLength[0]) return;
                if (nowMs - lastFlushAt[0] < 1500L && lastLength[0] >= 0) return;
                lastFlushAt[0] = nowMs;
                lastLength[0] = accumulatedLogs.length();
                job.setOutputLogs(accumulatedLogs);
                repositoryPort.saveJob(job);
            };
            ProvisioningExecutionResult result = switch (action) {
                case CREATE, UPGRADE -> driver.provision(provider, region, plan, cluster, inputVars, liveLogSink);
                case SCALE -> driver.scale(provider, region, plan, cluster, inputVars, liveLogSink);
                case DESTROY -> driver.destroy(provider, region, plan, cluster, inputVars, liveLogSink);
            };

            job.setOutputLogs(result.outputLogs());
            job.setErrorMessage(result.errorMessage());
            job.setStatus(result.success() ? ProvisioningJobStatus.SUCCEEDED : ProvisioningJobStatus.FAILED);
            job.setFinishedAt(Instant.now());
            repositoryPort.saveJob(job);

            if (result.success()) {
                if (action == ProvisioningAction.DESTROY) {
                    cluster.setStatus(ProvisionedClusterStatus.DESTROYED);
                    cluster.setDestroyedAt(Instant.now());
                } else {
                    cluster.setStatus(ProvisionedClusterStatus.RUNNING);
                    cluster.setProvisionedNodes(result.provisionedNodes());
                    if (result.tfStateWorkspace() != null) {
                        cluster.setTfStateWorkspace(result.tfStateWorkspace());
                    }
                    if (cluster.getLastBilledAt() == null) {
                        cluster.setLastBilledAt(Instant.now());
                    }
                }
                cluster.setUpdatedAt(Instant.now());
                repositoryPort.saveCluster(cluster);

                if (eventPublisherPort != null) {
                    if (action == ProvisioningAction.DESTROY) {
                        eventPublisherPort.publishClusterDestroyed(cluster);
                    } else {
                        eventPublisherPort.publishClusterProvisioned(cluster);
                    }
                }
            } else {
                if (action == ProvisioningAction.CREATE) {
                    compensateFailedCreateProvisioning(driver, provider, region, plan, cluster, inputVars);
                }
                cluster.setStatus(ProvisionedClusterStatus.FAILED);
                cluster.setUpdatedAt(Instant.now());
                repositoryPort.saveCluster(cluster);
                if (eventPublisherPort != null) {
                    eventPublisherPort.publishClusterProvisionFailed(cluster, result.errorMessage());
                }
            }
        } catch (Exception ex) {
            log.error("Provisioning job {} failed for cluster {}: {}", action, cluster.getClusterId(), ex.getMessage(), ex);
            if (action == ProvisioningAction.CREATE) {
                try {
                    InfrastructureProvisionerPort driver = resolveDriver(provider.getDriverType());
                    compensateFailedCreateProvisioning(driver, provider, region, plan, cluster, inputVars);
                } catch (Exception cleanupEx) {
                    log.error("Saga compensating destroy failed for cluster {}: {}", cluster.getClusterId(), cleanupEx.getMessage());
                }
            }
            job.setStatus(ProvisioningJobStatus.FAILED);
            job.setErrorMessage(ex.getMessage());
            job.setFinishedAt(Instant.now());
            repositoryPort.saveJob(job);

            cluster.setStatus(ProvisionedClusterStatus.FAILED);
            cluster.setUpdatedAt(Instant.now());
            repositoryPort.saveCluster(cluster);
            if (eventPublisherPort != null) {
                eventPublisherPort.publishClusterProvisionFailed(cluster, ex.getMessage());
            }
        }
    }

    private void compensateFailedCreateProvisioning(
            InfrastructureProvisionerPort driver,
            InfraProvider provider,
            InfraRegion region,
            ClusterNodePlan plan,
            ProvisionedCluster cluster,
            Map<String, Object> inputVars
    ) {
        try {
            log.warn("Saga compensating rollback: destroying partial cloud resources for failed CREATE cluster {}", cluster.getClusterId());
            driver.destroy(provider, region, plan, cluster, inputVars, ignored -> {});
        } catch (Exception destroyEx) {
            log.error("Saga compensating terraform destroy failed for cluster {}: {}", cluster.getClusterId(), destroyEx.getMessage());
        }
    }

    private InfrastructureProvisionerPort resolveDriver(DriverType driverType) {
        DriverType target = driverType != null ? driverType : DriverType.MOCK;
        if (target == DriverType.OPENTOFU_KUBESPRAY) {
            target = DriverType.OPENTOFU;
        }
        DriverType finalTarget = target;
        return provisionerDrivers.stream()
                .filter(d -> d.supportedDriver() == finalTarget)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No InfrastructureProvisionerPort adapter registered for driver: " + finalTarget));
    }

    private Map<String, Object> buildInputVars(
            InfraProvider provider,
            InfraRegion region,
            ClusterNodePlan plan,
            ProvisionedCluster cluster,
            String sshPublicKey,
            String agentManifestUrl,
            TopologyMode topologyMode,
            List<ClusterPlacementSpec> placements,
            ClusterEngine clusterEngine,
            ClusterSecurityConfig securityConfig,
            boolean forceWireguard
    ) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("cluster_id", cluster.getClusterId().toString());
        vars.put("cluster_name", cluster.getClusterName());
        vars.put("provider_code", provider.getCode());
        vars.put("region_code", region.getCode());
        vars.put("instance_type", plan.getProviderInstanceType());
        vars.put("vcpu", plan.getVcpu());
        vars.put("memory_gb", plan.getMemoryGb());
        vars.put("disk_gb", plan.getDiskGb());
        vars.put("node_count", cluster.getNodeCount());
        vars.put("high_availability", cluster.isHighAvailability());
        vars.put("k8s_version", cluster.getK8sVersion());
        ClusterEngine effectiveEngine = clusterEngine != null
                ? clusterEngine
                : (cluster.getK8sVersion() != null && cluster.getK8sVersion().toLowerCase().contains("k3s")
                        ? ClusterEngine.K3S
                        : ClusterEngine.K8S);
        vars.put("cluster_engine", effectiveEngine.name());
        if (sshPublicKey != null && !sshPublicKey.isBlank()) {
            vars.put("ssh_public_key", sshPublicKey);
        }
        if (agentManifestUrl != null && !agentManifestUrl.isBlank()) {
            vars.put("agent_manifest_url", agentManifestUrl);
        }
        if (provider.getProviderConfig() != null) {
            vars.put("provider_config", provider.getProviderConfig());
        }
        if (region.getRegionConfig() != null) {
            vars.put("region_config", region.getRegionConfig());
        }

        // Single vs Hybrid placements for K3s / Kubespray Multi-Cloud + On-Premise pipeline
        TopologyMode effectiveMode = topologyMode != null ? topologyMode
                : (placements != null && placements.size() > 1 ? TopologyMode.HYBRID : TopologyMode.SINGLE);
        vars.put("topology_mode", effectiveMode.name());

        boolean isWireguardRequired = forceWireguard || effectiveMode == TopologyMode.HYBRID
                || (placements != null && placements.stream().map(ClusterPlacementSpec::providerCode).distinct().count() > 1)
                || (placements != null && placements.stream().map(ClusterPlacementSpec::regionCode).distinct().count() > 1);
        vars.put("wireguard_required", isWireguardRequired);

        // Enterprise Security & HA config (defaults by SecurityProfile)
        ClusterSecurityConfig resolvedSec = (securityConfig != null
                ? securityConfig
                : new ClusterSecurityConfig(SecurityProfile.PRODUCTION_HA, null, null, null, null, null, null, null, null))
                .resolveWithDefaults(cluster.isHighAvailability(), isWireguardRequired);

        Map<String, Object> secMap = new LinkedHashMap<>();
        secMap.put("profile", resolvedSec.profile().name());
        secMap.put("private_api_server", Boolean.TRUE.equals(resolvedSec.privateApiServer()));
        secMap.put("allowed_api_cidrs", resolvedSec.allowedApiCidrs());
        secMap.put("allowed_ssh_cidrs", resolvedSec.allowedSshCidrs());
        secMap.put("secrets_encryption", Boolean.TRUE.equals(resolvedSec.secretsEncryption()));
        secMap.put("localhost_api_load_balancer", Boolean.TRUE.equals(resolvedSec.localhostApiLoadBalancer()));
        secMap.put("wireguard_preshared_key", Boolean.TRUE.equals(resolvedSec.wireguardPresharedKey()));
        secMap.put("os_cis_hardening", Boolean.TRUE.equals(resolvedSec.osCisHardening()));
        secMap.put("graceful_drain_on_scale", Boolean.TRUE.equals(resolvedSec.gracefulDrainOnScale()));
        vars.put("security", secMap);

        // Compute effective firewall CIDRs from security policy
        List<String> apiCidrs = Boolean.TRUE.equals(resolvedSec.privateApiServer())
                ? List.of()
                : (resolvedSec.allowedApiCidrs() != null && !resolvedSec.allowedApiCidrs().isEmpty()
                        ? resolvedSec.allowedApiCidrs() : List.of("0.0.0.0/0"));
        List<String> sshCidrs = (resolvedSec.allowedSshCidrs() != null && !resolvedSec.allowedSshCidrs().isEmpty())
                ? resolvedSec.allowedSshCidrs() : List.of("0.0.0.0/0");

        List<Map<String, Object>> resolvedPlacements = new ArrayList<>();
        if (placements != null && !placements.isEmpty()) {
            for (ClusterPlacementSpec p : placements) {
                InfraProvider pProvider = repositoryPort.findProviderByCode(p.providerCode()).orElse(provider);
                ClusterNodePlan pPlan = p.planCode() != null
                        ? repositoryPort.findNodePlanByCode(p.planCode()).orElse(plan)
                        : plan;
                Map<String, Object> mergedConfig = new LinkedHashMap<>();
                if (pProvider.getProviderConfig() != null) mergedConfig.putAll(pProvider.getProviderConfig());
                if (p.providerConfigOverrides() != null) mergedConfig.putAll(p.providerConfigOverrides());
                if (p.zoneCode() != null && !p.zoneCode().isBlank()) {
                    mergedConfig.put("zones", List.of(p.zoneCode()));
                }
                mergedConfig.put("kubernetes_api_source_ranges", apiCidrs);
                mergedConfig.put("ssh_source_ranges", sshCidrs);

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("provider_code", pProvider.getCode());
                entry.put("provider_module", resolveProviderModule(pProvider));
                entry.put("credentials_secret_ref", pProvider.getCredentialsSecretRef());
                entry.put("region_code", p.regionCode() != null ? p.regionCode() : region.getCode());
                entry.put("zone_code", p.zoneCode() != null ? p.zoneCode() : (p.regionCode() != null ? p.regionCode() : region.getCode()));
                entry.put("control_plane_count", Math.max(0, p.controlPlaneCount()));
                entry.put("worker_count", Math.max(0, p.workerCount()));
                entry.put("instance_type", pPlan.getProviderInstanceType());
                entry.put("disk_gb", pPlan.getDiskGb());
                entry.put("provider_config", mergedConfig);
                resolvedPlacements.add(entry);
            }
        } else {
            int cpCount = cluster.isHighAvailability() && cluster.getNodeCount() >= 3 ? 3 : 1;
            int wkCount = Math.max(0, cluster.getNodeCount() - cpCount);
            Map<String, Object> mergedConfig = new LinkedHashMap<>();
            if (provider.getProviderConfig() != null) mergedConfig.putAll(provider.getProviderConfig());
            mergedConfig.put("kubernetes_api_source_ranges", apiCidrs);
            mergedConfig.put("ssh_source_ranges", sshCidrs);

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("provider_code", provider.getCode());
            entry.put("provider_module", resolveProviderModule(provider));
            entry.put("credentials_secret_ref", provider.getCredentialsSecretRef());
            entry.put("region_code", region.getCode());
            entry.put("zone_code", region.getCode());
            entry.put("control_plane_count", cpCount);
            entry.put("worker_count", wkCount);
            entry.put("instance_type", plan.getProviderInstanceType());
            entry.put("disk_gb", plan.getDiskGb());
            entry.put("provider_config", mergedConfig);
            resolvedPlacements.add(entry);
        }
        vars.put("placements", resolvedPlacements);
        return vars;
    }

    private String resolveProviderModule(InfraProvider provider) {
        String raw = (provider.getModulePath() != null && !provider.getModulePath().isBlank())
                ? provider.getModulePath().trim().toLowerCase()
                : (provider.getCode() != null ? provider.getCode().trim().toLowerCase() : "");
        return switch (raw) {
            case "gcp-k3s", "gcp-k8s" -> "gcp";
            case "aws-k3s", "aws-k8s" -> "aws";
            case "digitalocean-k3s", "digitalocean-k8s", "do-k3s", "do-k8s" -> "digitalocean";
            case "proxmox-k3s", "proxmox-k8s" -> "proxmox";
            case "baremetal-k3s", "baremetal-k8s" -> "baremetal";
            default -> raw;
        };
    }
}

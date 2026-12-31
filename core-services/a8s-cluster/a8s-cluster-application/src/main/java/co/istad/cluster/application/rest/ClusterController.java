package co.istad.cluster.application.rest;

import co.istad.a8scommonsecurity.util.PlanEntitlementGuard;
import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.cluster.application.agent.AgentManifestRenderer;
import co.istad.cluster.application.agent.AgentSessionRegistry;
import co.istad.cluster.application.agent.AgentWebSocketHandler;
import co.istad.cluster.application.agent.ClusterHealthAgentService;
import co.istad.cluster.application.config.AgentProperties;
import co.istad.cluster.application.dto.AgentClusterResponse;
import co.istad.cluster.application.dto.AgentStatusResponse;
import co.istad.cluster.application.dto.ClusterResponse;
import co.istad.cluster.application.dto.CreateAgentClusterRequest;
import co.istad.cluster.application.dto.CreateClusterRequest;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.service.dto.ArgoCdAgentStatusInfo;
import co.istad.cluster.service.dto.ArgoCdPortForwardInfo;
import co.istad.cluster.service.dto.ClusterCompatibilityReport;
import co.istad.cluster.service.dto.ClusterMetricsStatus;
import co.istad.cluster.service.dto.ClusterRemovalPlan;
import co.istad.cluster.service.dto.LonghornPortForwardInfo;
import co.istad.cluster.service.port.input.CreateClusterUseCase;
import co.istad.cluster.service.port.input.DeleteClusterUseCase;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.input.RebootstrapClusterUseCase;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import co.istad.cluster.service.port.output.ClusterMetricsStatusPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

@RestController
@RequestMapping({"/api/v1/clusters", "/api/v1/cluster-deployments"})
@RequiredArgsConstructor
public class ClusterController {

    private final CreateClusterUseCase createClusterUseCase;
    private final GetClusterUseCase getClusterUseCase;
    private final RebootstrapClusterUseCase rebootstrapClusterUseCase;
    private final DeleteClusterUseCase deleteClusterUseCase;
    private final AgentProperties agentProperties;
    private final AgentSessionRegistry agentSessionRegistry;
    private final AgentWebSocketHandler agentWebSocketHandler;
    private final ClusterRepositoryPort clusterRepositoryPort;
    private final PlanEntitlementGuard planEntitlementGuard;
    private final ClusterMetricsStatusPort clusterMetricsStatusPort;
    private final WorkspaceOwnershipGuard workspaceOwnershipGuard;

    @Autowired(required = false)
    private ClusterBootstrapPort clusterBootstrapPort;

    @Autowired(required = false)
    private ClusterHealthAgentService clusterHealthAgentService;

    @org.springframework.beans.factory.annotation.Value("${a8s.dns.platform-domain:seang.shop}")
    private String defaultPlatformDomain;

    @GetMapping
    public ResponseEntity<List<ClusterResponse>> getAllClusters(
            @RequestParam(value = "includeManaged", defaultValue = "false") boolean includeManaged,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "sort", required = false, defaultValue = "createdAt,desc") String sort,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size,
            Authentication authentication
    ) {
        UUID callerUserId = resolveCallerUserId(authentication);
        String callerPlanTier = includeManaged ? planEntitlementGuard.getPlanTier(authentication) : "FREE";
        boolean isAdmin = TenantSecurityUtils.isAdmin(authentication);
        boolean isPaidPlan = "PLUS".equalsIgnoreCase(callerPlanTier)
                || "PRO".equalsIgnoreCase(callerPlanTier)
                || "PREMIUM".equalsIgnoreCase(callerPlanTier);

        Comparator<ClusterAggregate> comparator = "name,asc".equalsIgnoreCase(sort)
                ? Comparator.comparing(c -> c.getName() != null ? c.getName().toLowerCase() : "")
                : "createdAt,asc".equalsIgnoreCase(sort)
                ? Comparator.comparing(ClusterAggregate::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                : Comparator.comparing(ClusterAggregate::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()));

        List<ClusterAggregate> filtered = getClusterUseCase.getAllClusters()
                .stream()
                .filter(cluster -> {
                    boolean isManaged = "MANAGED".equalsIgnoreCase(cluster.getOwnershipType());
                    if (isManaged) {
                        if (!includeManaged) return false;
                        if (isAdmin) return true;
                        String tag = cluster.getPlanTierTag() != null ? cluster.getPlanTierTag().trim().toUpperCase() : "ALL";
                        if ("SHARED".equals(tag)) return !isPaidPlan;
                        if ("PAID".equals(tag)) return isPaidPlan;
                        if ("SELL".equals(tag)) return false; // Reserved for dedicated purchase, excluded from shared pool
                        return true; // ALL
                    }
                    return callerUserId != null && callerUserId.equals(cluster.getWorkspaceId());
                })
                .filter(cluster -> status == null || status.isBlank()
                        || (cluster.getStatus() != null && status.equalsIgnoreCase(cluster.getStatus().name())))
                .sorted(comparator)
                .toList();

        int total = filtered.size();
        List<ClusterResponse> responses = ((page != null && size != null && page >= 0 && size > 0)
                ? filtered.stream().skip((long) page * size).limit(size)
                : filtered.stream())
                .map(ClusterResponse::from)
                .collect(Collectors.toList());
        return ResponseEntity.ok()
                .header("X-Total-Count", String.valueOf(total))
                .body(responses);
    }

    @PostMapping
    public ResponseEntity<ClusterResponse> createCluster(
            @Valid @RequestBody CreateClusterRequest request,
            Authentication authentication
    ) {
        UUID callerUserId = resolveCallerUserId(authentication);
        UUID ownerWorkspaceId = callerUserId != null ? callerUserId : request.workspaceId();
        checkMonitoring(request.spokeMetricsMode(), request.metricsHost(), request.metricsPort());
        CreateClusterUseCase.CreateClusterCommand command = new CreateClusterUseCase.CreateClusterCommand(
                ownerWorkspaceId,
                request.name(),
                request.provider(),
                request.environment(),
                request.apiServerEndpoint(),
                request.kubeconfigEncrypted(),
                request.defaultIngressDomain(),
                request.storageProvider()
        );
        ClusterAggregate aggregate = createClusterUseCase.createCluster(command);
        boolean modified = false;
        if ("SELL".equalsIgnoreCase(request.planTierTag())) {
            aggregate.setPlanTierTag("SELL");
            modified = true;
        }
        if (request.spokeMetricsMode() != null && !request.spokeMetricsMode().isBlank()) {
            MonitoringChoice.apply(aggregate, request.spokeMetricsMode(), request.metricsHost(), request.metricsPort());
            modified = true;
        }
        if (modified) {
            aggregate = clusterRepositoryPort.save(aggregate);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(ClusterResponse.from(aggregate));
    }

    @PostMapping("/agent-token")
    public ResponseEntity<AgentClusterResponse> createAgentCluster(
            @Valid @RequestBody CreateAgentClusterRequest request,
            Authentication authentication
    ) {
        UUID callerUserId = resolveCallerUserId(authentication);
        UUID ownerWorkspaceId = callerUserId != null ? callerUserId : request.workspaceId();
        checkMonitoring(request.spokeMetricsMode(), request.metricsHost(), request.metricsPort());
        CreateClusterUseCase.CreateAgentClusterCommand command = new CreateClusterUseCase.CreateAgentClusterCommand(
                ownerWorkspaceId,
                request.name(),
                request.provider(),
                request.environment(),
                request.defaultIngressDomain(),
                request.storageProvider()
        );
        ClusterAggregate aggregate = createClusterUseCase.createAgentCluster(command);
        boolean agentModified = false;
        if (Boolean.TRUE.equals(request.autoBootstrap()) || "SELL".equalsIgnoreCase(request.planTierTag())) {
            aggregate.setPlanTierTag("SELL");
            agentModified = true;
        } else if ("FRESH".equalsIgnoreCase(request.planTierTag())) {
            aggregate.setPlanTierTag("FRESH");
            agentModified = true;
        }
        if (request.spokeMetricsMode() != null && !request.spokeMetricsMode().isBlank()) {
            MonitoringChoice.apply(aggregate, request.spokeMetricsMode(), request.metricsHost(), request.metricsPort());
            agentModified = true;
        }
        if (agentModified) {
            aggregate = clusterRepositoryPort.save(aggregate);
        }
        String baseUrl = agentProperties.getPublicBaseUrl().replaceAll("/+$", "");
        String manifestUrl = baseUrl + "/api/v1/clusters/install-agent.yaml?token=" + aggregate.getAgentToken();
        String installCommand = "kubectl apply -f \"" + manifestUrl + "\"";

        return ResponseEntity.status(HttpStatus.CREATED).body(new AgentClusterResponse(
                aggregate.getId(),
                aggregate.getWorkspaceId(),
                aggregate.getName(),
                aggregate.getProvider() != null ? aggregate.getProvider().name() : null,
                aggregate.getStatus() != null ? aggregate.getStatus().name() : null,
                aggregate.getEnvironment() != null ? aggregate.getEnvironment().name() : null,
                aggregate.getDefaultIngressDomain(),
                aggregate.getStorageProvider() != null ? aggregate.getStorageProvider().name() : null,
                aggregate.getConnectionMode(),
                aggregate.getOwnershipType() != null ? aggregate.getOwnershipType() : "BYOC",
                aggregate.getAgentToken(),
                installCommand,
                manifestUrl
        ));
    }

    @GetMapping(value = "/install-agent.yaml", produces = "text/yaml")
    public ResponseEntity<String> getInstallAgentManifest(@RequestParam("token") String token) {
        return getClusterUseCase.getClusterByAgentToken(token)
                .map(cluster -> {
                    if (agentSessionRegistry.isConnected(cluster.getId())) {
                        return ResponseEntity.status(HttpStatus.CONFLICT)
                                .contentType(MediaType.TEXT_PLAIN)
                                .body("Error: Agent token for cluster '" + cluster.getName()
                                        + "' is already in use by an active cluster. Generate a new cluster token to attach another Kubernetes cluster.\n");
                    }
                    String yaml = AgentManifestRenderer.render(
                            cluster,
                            agentProperties.getWsUrl(),
                            agentProperties.getImage(),
                            agentProperties.getGrpcTarget(),
                            agentProperties.isGrpcTls()
                    );
                    return ResponseEntity.ok()
                            .contentType(MediaType.parseMediaType("text/yaml"))
                            .body(yaml);
                })
                .orElse(ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body("# Error: Invalid or expired cluster agent token.\n"));
    }

    @PostMapping("/{id}/bootstrap")
    public ResponseEntity<AgentStatusResponse> startAgentBootstrap(@PathVariable UUID id, Authentication authentication) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, true)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<AgentStatusResponse>build();
                    }
                    boolean dispatched = agentWebSocketHandler.triggerBootstrap(id);
                    if (!dispatched) {
                        return ResponseEntity.status(HttpStatus.CONFLICT).body(new AgentStatusResponse(
                                cluster.getId(),
                                cluster.getName(),
                                cluster.getStatus() != null ? cluster.getStatus().name() : "UNKNOWN",
                                false,
                                cluster.getApiServerEndpoint(),
                                cluster.getDefaultIngressDomain(),
                                agentSessionRegistry.getLogs(cluster.getId())
                        ));
                    }
                    return ResponseEntity.accepted().body(new AgentStatusResponse(
                            cluster.getId(),
                            cluster.getName(),
                            "BOOTSTRAPPING",
                            true,
                            cluster.getApiServerEndpoint(),
                            cluster.getDefaultIngressDomain(),
                            agentSessionRegistry.getLogs(cluster.getId())
                    ));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/agent-status")
    public ResponseEntity<AgentStatusResponse> getAgentStatus(@PathVariable UUID id, Authentication authentication) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, false)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<AgentStatusResponse>build();
                    }
                    return ResponseEntity.ok(new AgentStatusResponse(
                            cluster.getId(),
                            cluster.getName(),
                            cluster.getStatus() != null ? cluster.getStatus().name() : "UNKNOWN",
                            agentSessionRegistry.isConnected(cluster.getId()),
                            cluster.getApiServerEndpoint(),
                            cluster.getDefaultIngressDomain(),
                            agentSessionRegistry.getLogs(cluster.getId())
                    ));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{id}/rebootstrap")
    public ResponseEntity<ClusterCompatibilityReport> rebootstrapCluster(@PathVariable UUID id, Authentication authentication) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        if (!canAccessCluster(cluster, authentication, true)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        ClusterCompatibilityReport report = rebootstrapClusterUseCase.rebootstrapCluster(id);
        return ResponseEntity.ok(report);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteCluster(
            @PathVariable UUID id,
            @RequestParam(value = "confirm", required = false) java.util.Set<String> confirmedTools,
            @RequestParam(value = "entryOnly", defaultValue = "false") boolean entryOnly,
            Authentication authentication
    ) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        if (!canAccessCluster(cluster, authentication, true)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (entryOnly) {
            deleteClusterUseCase.forgetCluster(id);
        } else {
            deleteClusterUseCase.deleteCluster(id, confirmedTools != null ? confirmedTools : java.util.Set.of());
        }
        return ResponseEntity.noContent().build();
    }

    /** Refuses a wrong address before a cluster is created, not after. */
    private static void checkMonitoring(String mode, String host, Integer port) {
        MonitoringChoice.apply(new ClusterAggregate(), mode, host, port);
    }

    @org.springframework.beans.factory.annotation.Value("${platform.telemetry.central-egress-ip:}")
    private String centralEgressIp = "";

    @org.springframework.beans.factory.annotation.Value("${platform.telemetry.spoke-metrics-mode:thanos_sidecar}")
    private String defaultMetricsMode = MonitoringChoice.GRPC;

    /** @param centralIp the address to allow in a firewall for gRPC; empty when it is not configured */
    public record MonitoringSetup(String centralIp, int grpcPort) {}

    @GetMapping("/monitoring-setup")
    public MonitoringSetup getMonitoringSetup() {
        return new MonitoringSetup(centralEgressIp.trim(), MonitoringChoice.GRPC_PORT);
    }

    public record MonitoringRequest(String mode, String host, Integer port) {}

    /** @param applying the setup runs again on the cluster, because the tools there must change */
    public record MonitoringChange(String mode, String address, boolean applying) {}

    @PatchMapping("/{id}/monitoring")
    public ResponseEntity<?> changeMonitoring(
            @PathVariable UUID id,
            @RequestBody MonitoringRequest request,
            Authentication authentication
    ) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        if (!canAccessCluster(cluster, authentication, true)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        var status = cluster.getStatus();
        if (status == ClusterStatus.BOOTSTRAPPING || status == ClusterStatus.DELETING) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(java.util.Map.of("message",
                    "A8S is working on this cluster right now. Try again when it has finished."));
        }
        String before = cluster.getSpokeMetricsMode() != null ? cluster.getSpokeMetricsMode() : defaultMetricsMode;
        String mode = MonitoringChoice.readMode(request.mode());
        if (MonitoringChoice.GRPC.equals(mode) && (request.host() == null || request.host().isBlank())) {
            return ResponseEntity.badRequest().body(java.util.Map.of("message", "Enter the VM's public IP or hostname."));
        }
        boolean switches = mode != null && !mode.equals(before) && status != ClusterStatus.PENDING;
        boolean direct = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        // Saving a switch that cannot be applied would leave A8S and the cluster disagreeing.
        if (switches && !direct && !agentSessionRegistry.isConnected(id)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(java.util.Map.of("message",
                    "The A8S agent on this cluster is offline, so monitoring cannot be switched now."));
        }
        MonitoringChoice.apply(cluster, request.mode(), request.host(), request.port());
        ClusterAggregate saved = clusterRepositoryPort.save(cluster);
        if (switches && direct) {
            Thread.startVirtualThread(() -> rebootstrapClusterUseCase.rebootstrapCluster(id));
        } else if (switches) {
            agentWebSocketHandler.triggerBootstrap(id);
        }
        return ResponseEntity.ok(new MonitoringChange(saved.getSpokeMetricsMode(), MonitoringChoice.addressOf(saved), switches));
    }

    /** Whether central monitoring receives this cluster's metrics. */
    @GetMapping("/{id}/metrics-status")
    public ResponseEntity<ClusterMetricsStatus> getMetricsStatus(@PathVariable UUID id, Authentication authentication) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        if (!canAccessCluster(cluster, authentication, true)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(clusterMetricsStatusPort.check(cluster));
    }

    /** What removing this cluster would delete. Read only. */
    @GetMapping("/{id}/removal-plan")
    public ResponseEntity<ClusterRemovalPlan> getRemovalPlan(@PathVariable UUID id, Authentication authentication) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        if (!canAccessCluster(cluster, authentication, true)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(deleteClusterUseCase.planRemoval(id));
    }

    @GetMapping("/namespace-readiness")
    public ResponseEntity<java.util.Map<String, Object>> getNamespaceReadiness(
            @RequestParam("namespace") String namespace,
            @RequestParam(value = "clusterId", required = false) UUID clusterId,
            Authentication authentication
    ) {
        if (namespace == null || namespace.isBlank() || clusterHealthAgentService == null) {
            return ResponseEntity.ok(java.util.Map.of(
                    "reachable", false,
                    "deployments", List.of(),
                    "services", List.of()
            ));
        }

        List<ClusterAggregate> candidates;
        if (clusterId != null) {
            candidates = getClusterUseCase.getClusterById(clusterId)
                    .filter(c -> canReadNamespace(c, namespace, authentication))
                    .map(List::of)
                    .orElse(List.of());
        } else {
            candidates = getClusterUseCase.getAllClusters().stream()
                    .filter(c -> canReadNamespace(c, namespace, authentication))
                    .filter(c -> c.getId() != null && agentSessionRegistry.isConnected(c.getId()))
                    .collect(Collectors.toList());
        }

        boolean anyReachable = false;
        List<java.util.Map<String, Object>> fallbackDeployments = List.of();
        List<java.util.Map<String, Object>> fallbackServices = List.of();

        for (ClusterAggregate cluster : candidates) {
            ClusterHealthAgentService.K8sResourceListResponse depsResp =
                    clusterHealthAgentService.fetchResources(cluster.getId(), "deployments", namespace.trim());
            if (!depsResp.connected()) continue;
            anyReachable = true;
            ClusterHealthAgentService.K8sResourceListResponse svcsResp =
                    clusterHealthAgentService.fetchResources(cluster.getId(), "services", namespace.trim());
            ClusterHealthAgentService.K8sResourceListResponse ingResp =
                    clusterHealthAgentService.fetchResources(cluster.getId(), "ingresses", namespace.trim());
            List<java.util.Map<String, Object>> deps = depsResp.items() != null ? depsResp.items() : List.of();
            List<java.util.Map<String, Object>> svcs = svcsResp.items() != null ? svcsResp.items() : List.of();
            List<java.util.Map<String, Object>> ings = ingResp.items() != null ? ingResp.items() : List.of();
            String baseDomain = (defaultPlatformDomain != null && !defaultPlatformDomain.isBlank())
                    ? defaultPlatformDomain.trim() : "seang.shop";
            String clusterDomain = cluster.getDefaultIngressDomain();
            if (clusterDomain == null || clusterDomain.isBlank() || baseDomain.equalsIgnoreCase(clusterDomain.trim())) {
                clusterDomain = "c-" + cluster.getId().toString().replace("-", "").substring(0, 8) + "." + baseDomain;
            }
            if (!deps.isEmpty() || !svcs.isEmpty()) {
                return ResponseEntity.ok(java.util.Map.of(
                        "reachable", true,
                        "clusterId", cluster.getId().toString(),
                        "clusterName", cluster.getName() != null ? cluster.getName() : "",
                        "clusterDomain", clusterDomain,
                        "deployments", deps,
                        "services", svcs,
                        "ingresses", ings
                ));
            }
            fallbackDeployments = deps;
            fallbackServices = svcs;
        }

        return ResponseEntity.ok(java.util.Map.of(
                "reachable", anyReachable,
                "deployments", fallbackDeployments,
                "services", fallbackServices,
                "ingresses", List.of()
        ));
    }

    @GetMapping("/namespace-pods")
    public ResponseEntity<java.util.Map<String, Object>> getNamespacePods(
            @RequestParam("namespace") String namespace,
            @RequestParam(value = "clusterId", required = false) UUID clusterId,
            Authentication authentication
    ) {
        if (namespace == null || namespace.isBlank() || clusterHealthAgentService == null) {
            return ResponseEntity.ok(java.util.Map.of(
                    "reachable", false,
                    "pods", List.of()
            ));
        }

        List<ClusterAggregate> candidates;
        if (clusterId != null) {
            candidates = getClusterUseCase.getClusterById(clusterId)
                    .filter(c -> canReadNamespace(c, namespace, authentication))
                    .map(List::of)
                    .orElse(List.of());
        } else {
            candidates = getClusterUseCase.getAllClusters().stream()
                    .filter(c -> canReadNamespace(c, namespace, authentication))
                    .filter(c -> c.getId() != null && agentSessionRegistry.isConnected(c.getId()))
                    .collect(Collectors.toList());
        }

        boolean anyReachable = false;
        List<java.util.Map<String, Object>> fallbackPods = List.of();
        for (ClusterAggregate cluster : candidates) {
            ClusterHealthAgentService.K8sResourceListResponse podsResp =
                    clusterHealthAgentService.fetchResources(cluster.getId(), "pods", namespace.trim());
            if (!podsResp.connected()) continue;
            anyReachable = true;
            List<java.util.Map<String, Object>> pods = podsResp.items() != null ? podsResp.items() : List.of();
            if (!pods.isEmpty()) {
                return ResponseEntity.ok(java.util.Map.of(
                        "reachable", true,
                        "clusterId", cluster.getId().toString(),
                        "clusterName", cluster.getName() != null ? cluster.getName() : "",
                        "pods", pods
                ));
            }
            fallbackPods = pods;
        }

        return ResponseEntity.ok(java.util.Map.of(
                "reachable", anyReachable,
                "pods", fallbackPods
        ));
    }

    @GetMapping("/pod-logs")
    public ResponseEntity<java.util.Map<String, Object>> getNamespacePodLogs(
            @RequestParam("namespace") String namespace,
            @RequestParam("podName") String podName,
            @RequestParam(value = "container", required = false) String container,
            @RequestParam(value = "tailLines", defaultValue = "200") int tailLines,
            @RequestParam(value = "clusterId", required = false) UUID clusterId,
            Authentication authentication
    ) {
        if (namespace == null || namespace.isBlank() || podName == null || podName.isBlank() || clusterHealthAgentService == null) {
            return ResponseEntity.ok(java.util.Map.of(
                    "connected", false,
                    "logs", "",
                    "containers", List.of(),
                    "error", "Namespace and podName are required."
            ));
        }

        int safeTailLines = Math.max(10, Math.min(tailLines, 2000));
        List<ClusterAggregate> candidates;
        if (clusterId != null) {
            candidates = getClusterUseCase.getClusterById(clusterId)
                    .filter(c -> canReadNamespace(c, namespace, authentication))
                    .map(List::of)
                    .orElse(List.of());
        } else {
            candidates = getClusterUseCase.getAllClusters().stream()
                    .filter(c -> canReadNamespace(c, namespace, authentication))
                    .filter(c -> c.getId() != null && agentSessionRegistry.isConnected(c.getId()))
                    .collect(Collectors.toList());
        }

        ClusterHealthAgentService.K8sPodLogsResponse lastResponse = null;
        for (ClusterAggregate cluster : candidates) {
            ClusterHealthAgentService.K8sPodLogsResponse resp = clusterHealthAgentService.fetchPodLogs(
                    cluster.getId(),
                    namespace.trim(),
                    podName.trim(),
                    container,
                    safeTailLines
            );
            lastResponse = resp;
            if (resp.connected() && (resp.errorMessage() == null || resp.errorMessage().isBlank())) {
                java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
                body.put("connected", true);
                body.put("clusterId", cluster.getId().toString());
                body.put("namespace", resp.namespace());
                body.put("podName", resp.podName());
                body.put("container", resp.container());
                body.put("containers", resp.containers() != null ? resp.containers() : List.of());
                body.put("logs", resp.logs() != null ? resp.logs() : "");
                body.put("error", null);
                return ResponseEntity.ok(body);
            }
        }

        java.util.Map<String, Object> fallback = new java.util.LinkedHashMap<>();
        fallback.put("connected", lastResponse != null && lastResponse.connected());
        fallback.put("namespace", namespace.trim());
        fallback.put("podName", podName.trim());
        fallback.put("container", container);
        fallback.put("containers", lastResponse != null && lastResponse.containers() != null ? lastResponse.containers() : List.of());
        fallback.put("logs", lastResponse != null && lastResponse.logs() != null ? lastResponse.logs() : "");
        fallback.put("error", lastResponse != null && lastResponse.errorMessage() != null
                ? lastResponse.errorMessage()
                : "No connected cluster found containing pod " + podName.trim() + ".");
        return ResponseEntity.ok(fallback);
    }

    @GetMapping("/{id}")
    public ResponseEntity<ClusterResponse> getClusterById(@PathVariable UUID id, Authentication authentication) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, false)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ClusterResponse>build();
                    }
                    return ResponseEntity.ok(ClusterResponse.from(cluster));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/workspace/{workspaceId}")
    public ResponseEntity<List<ClusterResponse>> getClustersByWorkspaceId(
            @PathVariable UUID workspaceId,
            Authentication authentication
    ) {
        UUID callerUserId = resolveCallerUserId(authentication);
        if (!isAdmin(authentication) && (callerUserId == null || !callerUserId.equals(workspaceId))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        List<ClusterResponse> responses = getClusterUseCase.getClustersByWorkspaceId(workspaceId)
                .stream()
                .map(ClusterResponse::from)
                .collect(Collectors.toList());
        return ResponseEntity.ok(responses);
    }

    @PostMapping("/{id}/longhorn-port-forward")
    public ResponseEntity<?> startLonghornPortForward(@PathVariable UUID id, Authentication authentication) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(java.util.Map.of("message", "Cluster bootstrap adapter is not configured."));
        }
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, true)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                    }
                    LonghornPortForwardInfo info = clusterBootstrapPort.startLonghornPortForward(cluster);
                    return ResponseEntity.ok((Object) info);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}/longhorn-port-forward")
    public ResponseEntity<Void> stopLonghornPortForward(@PathVariable UUID id, Authentication authentication) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        if (!canAccessCluster(cluster, authentication, true)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (clusterBootstrapPort != null) {
            clusterBootstrapPort.stopLonghornPortForward(id);
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/argocd-port-forward")
    public ResponseEntity<?> startArgoCdPortForward(@PathVariable UUID id, Authentication authentication) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(java.util.Map.of("message", "Cluster bootstrap adapter is not configured."));
        }
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, true)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                    }
                    ArgoCdPortForwardInfo info = clusterBootstrapPort.startArgoCdPortForward(cluster);
                    return ResponseEntity.ok((Object) info);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}/argocd-port-forward")
    public ResponseEntity<Void> stopArgoCdPortForward(@PathVariable UUID id, Authentication authentication) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        if (!canAccessCluster(cluster, authentication, true)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (clusterBootstrapPort != null) {
            clusterBootstrapPort.stopArgoCdPortForward(id);
        }
        return ResponseEntity.noContent().build();
    }

    /** @param bridge whether to go through the bridge: AUTO, ON or OFF; without it the saved choice stays */
    @PostMapping("/{id}/argocd-agent/connect")
    public ResponseEntity<?> connectArgoCdAgent(@PathVariable UUID id, @RequestParam(required = false) String bridge,
                                                Authentication authentication) {
        if (bridge != null && !java.util.Set.of("AUTO", "ON", "OFF").contains(bridge)) {
            return ResponseEntity.badRequest().body(java.util.Map.of("message", "Choose AUTO, ON or OFF for the bridge."));
        }
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(java.util.Map.of("message", "Cluster bootstrap adapter is not configured."));
        }
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, true)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                    }
                    if (bridge != null) {
                        cluster.setBridgeMode(bridge);
                    }
                    cluster.setArgocdAgentStatus("CONNECTING");
                    clusterRepositoryPort.save(cluster);
                    agentSessionRegistry.appendLog(cluster.getId(), "Connecting Argo CD Agent to Central Hub in background...");
                    Thread.startVirtualThread(() -> {
                        try {
                            ArgoCdAgentStatusInfo info = clusterBootstrapPort.connectArgoCdAgent(cluster);
                            getClusterUseCase.getClusterById(cluster.getId()).ifPresent(fresh -> {
                                fresh.setArgocdAgentStatus(info.status());
                                if ("CONNECTED".equals(info.status()) || "CONNECTING".equals(info.status())) {
                                    fresh.setArgocdAgentConnectedAt(java.time.Instant.now());
                                }
                                clusterRepositoryPort.save(fresh);
                            });
                            agentSessionRegistry.appendLog(cluster.getId(), "Argo CD Agent: " + info.status() + " — " + info.message());
                        } catch (Exception ex) {
                            getClusterUseCase.getClusterById(cluster.getId()).ifPresent(fresh -> {
                                fresh.setArgocdAgentStatus("FAILED");
                                clusterRepositoryPort.save(fresh);
                            });
                            agentSessionRegistry.appendLog(cluster.getId(), "FAILED connecting Argo CD Agent: " + ex.getMessage());
                        }
                    });
                    ArgoCdAgentStatusInfo accepted = new ArgoCdAgentStatusInfo(
                            cluster.getId(), true, true, false, "CONNECTING",
                            null, "managed",
                            "Connecting to Argo CD. This can take a minute."
                    );
                    return ResponseEntity.ok((Object) accepted);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/argocd-agent/status")
    public ResponseEntity<?> getArgoCdAgentStatus(@PathVariable UUID id, Authentication authentication) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(java.util.Map.of("message", "Cluster bootstrap adapter is not configured."));
        }
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, false)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                    }
                    ArgoCdAgentStatusInfo info = clusterBootstrapPort.getArgoCdAgentStatus(cluster);
                    if (info.status() != null && !info.status().equals(cluster.getArgocdAgentStatus())) {
                        cluster.setArgocdAgentStatus(info.status());
                        if ("CONNECTED".equals(info.status()) && cluster.getArgocdAgentConnectedAt() == null) {
                            cluster.setArgocdAgentConnectedAt(java.time.Instant.now());
                        }
                        clusterRepositoryPort.save(cluster);
                    }
                    return ResponseEntity.ok((Object) info);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}/argocd-agent/disconnect")
    public ResponseEntity<?> disconnectArgoCdAgent(@PathVariable UUID id, Authentication authentication) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(java.util.Map.of("message", "Cluster bootstrap adapter is not configured."));
        }
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canAccessCluster(cluster, authentication, true)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
                    }
                    ArgoCdAgentStatusInfo info = clusterBootstrapPort.disconnectArgoCdAgent(cluster);
                    cluster.setArgocdAgentStatus(info.status());
                    cluster.setArgocdAgentConnectedAt(null);
                    clusterRepositoryPort.save(cluster);
                    return ResponseEntity.ok((Object) info);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    private UUID resolveCallerUserId(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Jwt jwt) {
            for (String claim : List.of("uuid", "userId", "sub")) {
                String value = jwt.getClaimAsString(claim);
                if (value != null && !value.isBlank()) {
                    try {
                        return UUID.fromString(value.trim());
                    } catch (IllegalArgumentException ignored) {
                        // Try next claim
                    }
                }
            }
        }
        return null;
    }

    private boolean isAdmin(Authentication authentication) {
        if (authentication == null || authentication.getAuthorities() == null) {
            return false;
        }
        return authentication.getAuthorities().stream()
                .anyMatch(a -> {
                    String role = a.getAuthority();
                    return "ROLE_ADMIN".equalsIgnoreCase(role)
                            || "ROLE_SUPER_ADMIN".equalsIgnoreCase(role)
                            || "ADMIN".equalsIgnoreCase(role)
                            || "SUPER_ADMIN".equalsIgnoreCase(role);
                });
    }

    /**
     * A shared cluster holds many customers, so seeing the cluster is not enough to read a namespace in it: that must
     * belong to one of the caller's own or joined workspaces. On their own cluster everything is theirs.
     */
    private boolean canReadNamespace(ClusterAggregate cluster, String namespace, Authentication authentication) {
        if (!canAccessCluster(cluster, authentication, false)) return false;
        return !"MANAGED".equalsIgnoreCase(cluster.getOwnershipType())
                || workspaceOwnershipGuard.canAccessNamespace(namespace.trim(), authentication);
    }

    private boolean canAccessCluster(ClusterAggregate cluster, Authentication authentication, boolean requireWrite) {
        if (isAdmin(authentication)) {
            return true;
        }
        boolean isManaged = "MANAGED".equalsIgnoreCase(cluster.getOwnershipType());
        if (isManaged) {
            return !requireWrite;
        }
        UUID callerUserId = resolveCallerUserId(authentication);
        return callerUserId != null && callerUserId.equals(cluster.getWorkspaceId());
    }

    /**
     * Only the user's own dedicated (bought) or imported (BYOC) clusters may be explored
     * in the tenant Kubernetes Resource Explorer. Shared platform quota clusters ("MANAGED")
     * are strictly excluded for non-admin users.
     */
    private boolean canExploreOwnedCluster(ClusterAggregate cluster, Authentication authentication) {
        if (isAdmin(authentication)) {
            return true;
        }
        if ("MANAGED".equalsIgnoreCase(cluster.getOwnershipType())) {
            return false;
        }
        UUID callerUserId = resolveCallerUserId(authentication);
        return callerUserId != null && callerUserId.equals(cluster.getWorkspaceId());
    }

    // ------------------------------------------------------------------
    // User-Scoped Kubernetes Resource Explorer (Owned & Imported Clusters)
    // ------------------------------------------------------------------

    @GetMapping("/{id}/health")
    public ResponseEntity<ClusterHealthAgentService.ClusterHealthResponse> getClusterHealth(
            @PathVariable UUID id,
            Authentication authentication
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canExploreOwnedCluster(cluster, authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ClusterHealthAgentService.ClusterHealthResponse>build();
                    }
                    if (clusterHealthAgentService == null) {
                        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).<ClusterHealthAgentService.ClusterHealthResponse>build();
                    }
                    return ResponseEntity.ok(clusterHealthAgentService.fetchClusterHealth(cluster.getId()));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/k8s/overview")
    public ResponseEntity<ClusterHealthAgentService.K8sDashboardOverview> getK8sOverview(
            @PathVariable UUID id,
            @RequestParam(required = false) String namespace,
            Authentication authentication
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canExploreOwnedCluster(cluster, authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ClusterHealthAgentService.K8sDashboardOverview>build();
                    }
                    if (clusterHealthAgentService == null) {
                        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).<ClusterHealthAgentService.K8sDashboardOverview>build();
                    }
                    return ResponseEntity.ok(clusterHealthAgentService.fetchDashboardOverview(cluster.getId(), namespace));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/k8s/resources")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceListResponse> getK8sResources(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace,
            Authentication authentication
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canExploreOwnedCluster(cluster, authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ClusterHealthAgentService.K8sResourceListResponse>build();
                    }
                    if (clusterHealthAgentService == null) {
                        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).<ClusterHealthAgentService.K8sResourceListResponse>build();
                    }
                    return ResponseEntity.ok(clusterHealthAgentService.fetchResources(cluster.getId(), kind, namespace));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/k8s/pods/{namespace}/{podName}/logs")
    public ResponseEntity<ClusterHealthAgentService.K8sPodLogsResponse> getK8sPodLogs(
            @PathVariable UUID id,
            @PathVariable String namespace,
            @PathVariable String podName,
            @RequestParam(required = false) String container,
            @RequestParam(defaultValue = "200") int tailLines,
            Authentication authentication
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canExploreOwnedCluster(cluster, authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ClusterHealthAgentService.K8sPodLogsResponse>build();
                    }
                    if (clusterHealthAgentService == null) {
                        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).<ClusterHealthAgentService.K8sPodLogsResponse>build();
                    }
                    return ResponseEntity.ok(clusterHealthAgentService.fetchPodLogs(cluster.getId(), namespace, podName, container, tailLines));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}/k8s/pods/{namespace}/{podName}")
    public ResponseEntity<ClusterHealthAgentService.K8sActionResponse> deleteK8sPod(
            @PathVariable UUID id,
            @PathVariable String namespace,
            @PathVariable String podName,
            Authentication authentication
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canExploreOwnedCluster(cluster, authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ClusterHealthAgentService.K8sActionResponse>build();
                    }
                    if (clusterHealthAgentService == null) {
                        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).<ClusterHealthAgentService.K8sActionResponse>build();
                    }
                    return ResponseEntity.ok(clusterHealthAgentService.deletePod(cluster.getId(), namespace, podName));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    private ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> runOwnedResourceOp(
            UUID id,
            Authentication authentication,
            java.util.function.Supplier<ClusterHealthAgentService.K8sResourceResponse> operation
    ) {
        var clusterOpt = getClusterUseCase.getClusterById(id);
        if (clusterOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        if (!canExploreOwnedCluster(clusterOpt.get(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                    new ClusterHealthAgentService.K8sResourceResponse(false, 403,
                            "You can only manage Kubernetes resources on your own bought or imported clusters.", ""));
        }
        if (clusterHealthAgentService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(
                    new ClusterHealthAgentService.K8sResourceResponse(false, 503,
                            "Cluster health agent service is unavailable.", ""));
        }
        ClusterHealthAgentService.K8sResourceResponse result = operation.get();
        int status = result.success() ? 200 : (result.statusCode() >= 400 && result.statusCode() < 600 ? result.statusCode() : 502);
        return ResponseEntity.status(status).body(result);
    }

    @GetMapping("/{id}/k8s/resource")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> getK8sResource(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace,
            @RequestParam String name,
            Authentication authentication
    ) {
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.getResource(id, kind, namespace, name));
    }

    @PutMapping("/{id}/k8s/resource")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> updateK8sResource(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace,
            @RequestParam String name,
            @RequestBody String body,
            Authentication authentication
    ) {
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.updateResource(id, kind, namespace, name, body));
    }

    @DeleteMapping("/{id}/k8s/resource")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> deleteK8sResource(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace,
            @RequestParam String name,
            Authentication authentication
    ) {
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.deleteResource(id, kind, namespace, name));
    }

    public record K8sScaleRequest(String kind, String namespace, String name, Integer replicas) {}

    @PostMapping("/{id}/k8s/resource/scale")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> scaleK8sResource(
            @PathVariable UUID id,
            @RequestBody K8sScaleRequest req,
            Authentication authentication
    ) {
        int replicas = req.replicas() == null ? -1 : req.replicas();
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.scaleResource(id, req.kind(), req.namespace(), req.name(), replicas));
    }

    public record K8sResourceRef(String kind, String namespace, String name, Boolean flag) {}

    @PostMapping("/{id}/k8s/resource/restart")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> restartK8sResource(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            Authentication authentication
    ) {
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.restartResource(id, req.kind(), req.namespace(), req.name()));
    }

    @PostMapping("/{id}/k8s/resource/trigger")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> triggerK8sCronJob(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            Authentication authentication
    ) {
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.triggerCronJob(id, req.namespace(), req.name()));
    }

    @PostMapping("/{id}/k8s/resource/suspend")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> suspendK8sCronJob(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            Authentication authentication
    ) {
        boolean suspend = req.flag() == null || req.flag();
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.setCronJobSuspend(id, req.namespace(), req.name(), suspend));
    }

    @PostMapping("/{id}/k8s/resource/cordon")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> cordonK8sNode(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            Authentication authentication
    ) {
        boolean unschedulable = req.flag() == null || req.flag();
        return runOwnedResourceOp(id, authentication,
                () -> clusterHealthAgentService.setNodeUnschedulable(id, req.name(), unschedulable));
    }

    @GetMapping("/{id}/k8s/workloads/{kind}/{namespace}/{name}/pods")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceListResponse> getK8sWorkloadPods(
            @PathVariable UUID id,
            @PathVariable String kind,
            @PathVariable String namespace,
            @PathVariable String name,
            Authentication authentication
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (!canExploreOwnedCluster(cluster, authentication)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN).<ClusterHealthAgentService.K8sResourceListResponse>build();
                    }
                    if (clusterHealthAgentService == null) {
                        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).<ClusterHealthAgentService.K8sResourceListResponse>build();
                    }
                    return ResponseEntity.ok(clusterHealthAgentService.fetchWorkloadPods(cluster.getId(), kind, namespace, name));
                })
                .orElse(ResponseEntity.notFound().build());
    }
}

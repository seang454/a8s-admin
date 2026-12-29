package co.istad.cluster.application.rest;

import co.istad.cluster.application.agent.AgentSessionRegistry;
import co.istad.cluster.application.agent.AgentWebSocketHandler;
import co.istad.cluster.application.agent.ClusterHealthAgentService;
import co.istad.cluster.application.config.AgentProperties;
import co.istad.cluster.application.dto.AgentClusterResponse;
import co.istad.cluster.application.dto.AgentStatusResponse;
import co.istad.cluster.application.dto.ClusterResponse;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.domain.enums.ClusterEnvironment;
import co.istad.cluster.domain.enums.ClusterProvider;
import co.istad.cluster.domain.enums.StorageProvider;
import co.istad.cluster.service.dto.ArgoCdAgentStatusInfo;
import co.istad.cluster.service.port.input.CreateClusterUseCase;
import co.istad.cluster.service.port.input.DeleteClusterUseCase;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import co.istad.cluster.service.port.output.ClusterBootstrapPort;
import co.istad.cluster.service.port.output.ClusterRepositoryPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/admin/clusters")
@PreAuthorize("hasAnyRole('ADMIN', 'SUPER_ADMIN')")
@RequiredArgsConstructor
public class AdminClusterController {

    private final CreateClusterUseCase createClusterUseCase;
    private final GetClusterUseCase getClusterUseCase;
    private final DeleteClusterUseCase deleteClusterUseCase;
    private final AgentProperties agentProperties;
    private final AgentSessionRegistry agentSessionRegistry;
    private final AgentWebSocketHandler agentWebSocketHandler;
    private final ClusterHealthAgentService clusterHealthAgentService;
    private final co.istad.cluster.application.agent.ExecTicketService execTicketService;
    private final ClusterRepositoryPort clusterRepositoryPort;
    private final co.istad.cluster.service.port.output.ClusterMetricsStatusPort clusterMetricsStatusPort;
    private final co.istad.cluster.application.scheduler.CentralTargetsScheduler centralTargetsScheduler;
    private final co.istad.cluster.service.port.output.TrustedOwnersPort trustedOwnersPort;

    @Autowired(required = false)
    private ClusterBootstrapPort clusterBootstrapPort;

    public record CreateManagedClusterRequest(
            String name,
            ClusterProvider provider,
            ClusterEnvironment environment,
            String defaultIngressDomain,
            StorageProvider storageProvider,
            String planTierTag,
            String spokeMetricsMode,
            String metricsHost,
            Integer metricsPort
    ) {}

    public record UpdateManagedClusterRequest(
            String planTierTag,
            String ownershipType,
            String name,
            ClusterEnvironment environment,
            String spokeMetricsMode,
            String metricsHost,
            Integer metricsPort
    ) {}

    /** What a cluster without its own choice gets. */
    @org.springframework.beans.factory.annotation.Value("${platform.telemetry.spoke-metrics-mode:thanos_sidecar}")
    private String defaultMetricsMode = "thanos_sidecar";

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> listAllClusters(
            @RequestParam(value = "ownershipType", required = false) String ownershipType,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "sort", required = false, defaultValue = "createdAt,desc") String sort,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size
    ) {
        Comparator<ClusterAggregate> comparator = "name,asc".equalsIgnoreCase(sort)
                ? Comparator.comparing(c -> c.getName() != null ? c.getName().toLowerCase() : "")
                : "name,desc".equalsIgnoreCase(sort)
                ? Comparator.comparing((ClusterAggregate c) -> c.getName() != null ? c.getName().toLowerCase() : "").reversed()
                : "createdAt,asc".equalsIgnoreCase(sort)
                ? Comparator.comparing(ClusterAggregate::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                : Comparator.comparing(ClusterAggregate::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder()));

        List<ClusterAggregate> filtered = getClusterUseCase.getAllClusters().stream()
                .filter(c -> ownershipType == null || ownershipType.isBlank()
                        || ownershipType.equalsIgnoreCase(c.getOwnershipType() != null ? c.getOwnershipType() : "BYOC"))
                .filter(c -> status == null || status.isBlank()
                        || (c.getStatus() != null && status.equalsIgnoreCase(c.getStatus().name())))
                .sorted(comparator)
                .toList();

        int total = filtered.size();
        List<ClusterAggregate> sliced = (page != null && size != null && page >= 0 && size > 0)
                ? filtered.stream().skip((long) page * size).limit(size).toList()
                : filtered;

        java.util.Set<UUID> trusted = trustedOwnersPort.findAll();
        List<Map<String, Object>> result = sliced.stream()
                .map(c -> {
                    ClusterResponse base = ClusterResponse.from(c);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", base.id());
                    item.put("workspaceId", base.workspaceId());
                    item.put("name", base.name());
                    item.put("provider", base.provider());
                    item.put("status", base.status());
                    item.put("environment", base.environment());
                    item.put("apiServerEndpoint", base.apiServerEndpoint());
                    item.put("defaultIngressDomain", base.defaultIngressDomain());
                    item.put("storageProvider", base.storageProvider());
                    item.put("connectionMode", base.connectionMode());
                    item.put("ownershipType", base.ownershipType());
                    item.put("planTierTag", base.planTierTag());
                    item.put("argocdAgentStatus", base.argocdAgentStatus());
                    item.put("spokeMetricsMode", metricsModeOf(c));
                    item.put("metricsAddress", MonitoringChoice.addressOf(c));
                    item.put("metricsApproval", MonitoringChoice.approvalOf(c));
                    item.put("metricsProblem", c.metricsProblemNow());
                    item.put("metricsNeedsAdmin", centralTargetsScheduler.needsAdmin(c));
                    item.put("ownerTrusted", c.getWorkspaceId() != null && trusted.contains(c.getWorkspaceId()));
                    item.put("agentConnected", agentSessionRegistry.isConnected(c.getId()));
                    item.put("createdAt", c.getCreatedAt());
                    return item;
                })
                .toList();
        return ResponseEntity.ok()
                .header("X-Total-Count", String.valueOf(total))
                .body(result);
    }

    @PostMapping
    public ResponseEntity<AgentClusterResponse> createManagedCluster(@RequestBody CreateManagedClusterRequest request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        // Refuses a wrong choice before the cluster is created, not after
        MonitoringChoice.apply(new ClusterAggregate(), request.spokeMetricsMode(), request.metricsHost(), request.metricsPort());
        CreateClusterUseCase.CreateAgentClusterCommand command = new CreateClusterUseCase.CreateAgentClusterCommand(
                null,
                request.name().trim(),
                request.provider() != null ? request.provider() : ClusterProvider.K3S,
                request.environment() != null ? request.environment() : ClusterEnvironment.PRODUCTION,
                request.defaultIngressDomain(),
                request.storageProvider() != null ? request.storageProvider() : StorageProvider.LOCAL_STORAGE
        );
        ClusterAggregate aggregate = createClusterUseCase.createManagedAgentCluster(command);
        aggregate.setPlanTierTag(normalizePlanTierTag(request.planTierTag()));
        MonitoringChoice.apply(aggregate, request.spokeMetricsMode(), request.metricsHost(), request.metricsPort());
        aggregate = clusterRepositoryPort.save(aggregate);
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
                "MANAGED",
                aggregate.getAgentToken(),
                installCommand,
                manifestUrl
        ));
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Map<String, Object>> updateCluster(
            @PathVariable UUID id,
            @RequestBody UpdateManagedClusterRequest request
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    if (request != null && request.planTierTag() != null && !request.planTierTag().isBlank()) {
                        cluster.setPlanTierTag(normalizePlanTierTag(request.planTierTag()));
                    }
                    if (request != null && request.ownershipType() != null && !request.ownershipType().isBlank()) {
                        String normalizedOwnership = "MANAGED".equalsIgnoreCase(request.ownershipType().trim()) ? "MANAGED" : "BYOC";
                        cluster.setOwnershipType(normalizedOwnership);
                    }
                    if (request != null && request.name() != null && !request.name().isBlank()) {
                        cluster.setName(request.name().trim());
                    }
                    if (request != null && request.environment() != null) {
                        cluster.setEnvironment(request.environment());
                    }
                    // A new mode takes effect on the next bootstrap
                    if (request != null) {
                        MonitoringChoice.apply(cluster, request.spokeMetricsMode(), request.metricsHost(), request.metricsPort());
                    }
                    ClusterAggregate saved = clusterRepositoryPort.save(cluster);
                    ClusterResponse base = ClusterResponse.from(saved);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", base.id());
                    item.put("name", base.name());
                    item.put("ownershipType", base.ownershipType());
                    item.put("planTierTag", base.planTierTag());
                    item.put("environment", base.environment());
                    item.put("status", base.status());
                    item.put("spokeMetricsMode", metricsModeOf(saved));
                    item.put("metricsAddress", MonitoringChoice.addressOf(saved));
                    item.put("metricsApproval", MonitoringChoice.approvalOf(saved));
                    centralTargetsScheduler.syncSoon();
                    return ResponseEntity.ok(item);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    private String metricsModeOf(ClusterAggregate cluster) {
        String chosen = cluster.getSpokeMetricsMode();
        return chosen != null && !chosen.isBlank() ? chosen : defaultMetricsMode;
    }

    private String normalizePlanTierTag(String raw) {
        if (raw == null || raw.isBlank()) return "ALL";
        return switch (raw.trim().toUpperCase()) {
            case "SHARED", "FREE", "FREE_EDU" -> "SHARED";
            case "PAID", "PRO", "PROD" -> "PAID";
            case "SELL", "DEDICATED", "FOR_SALE" -> "SELL";
            default -> "ALL";
        };
    }

    /** Whether A8S updates the central list by itself, and whether that works. */
    @GetMapping("/central-monitoring")
    public co.istad.cluster.application.scheduler.CentralTargetsScheduler.State getCentralMonitoring() {
        return centralTargetsScheduler.state();
    }

    /** @param address what the admin saw, so nobody approves an address that changed a moment ago */
    public record MetricsDecision(boolean approve, String address) {}

    @PostMapping("/{id}/metrics-approval")
    public ResponseEntity<?> decideMetrics(@PathVariable UUID id, @RequestBody MetricsDecision decision) {
        ClusterAggregate cluster = getClusterUseCase.getClusterById(id).orElse(null);
        if (cluster == null) {
            return ResponseEntity.notFound().build();
        }
        String refusal = decide(cluster, decision.address(), decision.approve());
        if (refusal != null) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", refusal));
        }
        centralTargetsScheduler.syncSoon();
        return ResponseEntity.ok(Map.of("metricsApproval", MonitoringChoice.approvalOf(cluster)));
    }

    public record MetricsItem(UUID id, String address) {}

    public record MetricsDecisions(boolean approve, List<MetricsItem> items) {}

    private static final int MOST_DECISIONS = 200;

    /** The same for many clusters. Those that changed meanwhile are left alone and reported back. */
    @PostMapping("/metrics-approvals")
    public ResponseEntity<?> decideManyMetrics(@RequestBody MetricsDecisions decisions) {
        if (decisions.items() == null || decisions.items().isEmpty() || decisions.items().size() > MOST_DECISIONS) {
            return ResponseEntity.badRequest().body(Map.of("message", "Choose 1 to " + MOST_DECISIONS + " clusters."));
        }
        Map<UUID, String> decided = new LinkedHashMap<>();
        List<UUID> skipped = new java.util.ArrayList<>();
        for (MetricsItem item : decisions.items()) {
            ClusterAggregate cluster = item.id() == null ? null : getClusterUseCase.getClusterById(item.id()).orElse(null);
            if (cluster != null && decide(cluster, item.address(), decisions.approve()) == null) {
                decided.put(item.id(), MonitoringChoice.approvalOf(cluster));
            } else if (item.id() != null) {
                skipped.add(item.id());
            }
        }
        centralTargetsScheduler.syncSoon();
        return ResponseEntity.ok(Map.of("decided", decided, "skipped", skipped));
    }

    /** @return why it was not done, or null */
    private String decide(ClusterAggregate cluster, String address, boolean approve) {
        if (cluster.metricsAddress() == null || !cluster.metricsAddress().equals(address)) {
            return "The owner changed the address in the meantime. Check the new one.";
        }
        if (approve && cluster.metricsProblemNow() != null) {
            return "The check failed, so this cannot be approved. A8S approves it by itself once the right cluster answers.";
        }
        cluster.decideMetrics(approve);
        clusterRepositoryPort.save(cluster);
        return null;
    }

    /** From now on this owner's gRPC clusters are approved without waiting for a check or an admin. */
    @PutMapping("/trusted-owners/{ownerId}")
    public ResponseEntity<Void> trustOwner(@PathVariable UUID ownerId) {
        trustedOwnersPort.trust(ownerId);
        centralTargetsScheduler.approveTrusted();
        centralTargetsScheduler.syncSoon();
        return ResponseEntity.noContent().build();
    }

    /** Clusters that are already approved stay so. */
    @DeleteMapping("/trusted-owners/{ownerId}")
    public ResponseEntity<Void> distrustOwner(@PathVariable UUID ownerId) {
        trustedOwnersPort.distrust(ownerId);
        return ResponseEntity.noContent().build();
    }

    /** Whether central monitoring receives this cluster's metrics. */
    @GetMapping("/{id}/metrics-status")
    public ResponseEntity<co.istad.cluster.service.dto.ClusterMetricsStatus> getMetricsStatus(@PathVariable UUID id) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterMetricsStatusPort.check(cluster)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/health")
    public ResponseEntity<ClusterHealthAgentService.ClusterHealthResponse> getClusterHealth(@PathVariable UUID id) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterHealthAgentService.fetchClusterHealth(cluster.getId())))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/k8s/overview")
    public ResponseEntity<ClusterHealthAgentService.K8sDashboardOverview> getK8sOverview(
            @PathVariable UUID id,
            @RequestParam(required = false) String namespace
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterHealthAgentService.fetchDashboardOverview(cluster.getId(), namespace)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/k8s/resources")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceListResponse> getK8sResources(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterHealthAgentService.fetchResources(cluster.getId(), kind, namespace)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/k8s/pods/{namespace}/{podName}/logs")
    public ResponseEntity<ClusterHealthAgentService.K8sPodLogsResponse> getK8sPodLogs(
            @PathVariable UUID id,
            @PathVariable String namespace,
            @PathVariable String podName,
            @RequestParam(required = false) String container,
            @RequestParam(defaultValue = "200") int tailLines
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterHealthAgentService.fetchPodLogs(cluster.getId(), namespace, podName, container, tailLines)))
                .orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}/k8s/pods/{namespace}/{podName}")
    public ResponseEntity<ClusterHealthAgentService.K8sActionResponse> deleteK8sPod(
            @PathVariable UUID id,
            @PathVariable String namespace,
            @PathVariable String podName
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterHealthAgentService.deletePod(cluster.getId(), namespace, podName)))
                .orElse(ResponseEntity.notFound().build());
    }

    // ------------------------------------------------------------------
    // Generic Kubernetes resource operations (Edit / Delete / Scale / ...)
    // ------------------------------------------------------------------

    private static final org.slf4j.Logger K8S_AUDIT = org.slf4j.LoggerFactory.getLogger("k8s-audit");

    private static boolean isSuperAdmin(org.springframework.security.core.Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_SUPER_ADMIN".equals(a.getAuthority()));
    }

    private static String actor(org.springframework.security.core.Authentication auth) {
        return auth == null ? "unknown" : auth.getName();
    }

    private ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> forbiddenSecrets() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(
                new ClusterHealthAgentService.K8sResourceResponse(false, 403,
                        "Only SUPER_ADMIN can read or modify Secrets.", ""));
    }

    private static boolean isSecretKind(String kind) {
        return kind != null && "secrets".equalsIgnoreCase(kind.trim());
    }

    private ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> runResourceOp(
            UUID id,
            org.springframework.security.core.Authentication auth,
            String action,
            String kind,
            String namespace,
            String name,
            java.util.function.Supplier<ClusterHealthAgentService.K8sResourceResponse> operation
    ) {
        if (getClusterUseCase.getClusterById(id).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ClusterHealthAgentService.K8sResourceResponse result = operation.get();
        K8S_AUDIT.info("actor={} cluster={} action={} kind={} namespace={} name={} success={} status={}",
                actor(auth), id, action, kind, namespace, name, result.success(), result.statusCode());
        int status = result.success() ? 200 : (result.statusCode() >= 400 && result.statusCode() < 600 ? result.statusCode() : 502);
        return ResponseEntity.status(status).body(result);
    }

    @GetMapping("/{id}/k8s/resource")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> getK8sResource(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace,
            @RequestParam String name,
            org.springframework.security.core.Authentication auth
    ) {
        if (isSecretKind(kind) && !isSuperAdmin(auth)) return forbiddenSecrets();
        return runResourceOp(id, auth, "get", kind, namespace, name,
                () -> clusterHealthAgentService.getResource(id, kind, namespace, name));
    }

    @PutMapping("/{id}/k8s/resource")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> updateK8sResource(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace,
            @RequestParam String name,
            @RequestBody String body,
            org.springframework.security.core.Authentication auth
    ) {
        if (isSecretKind(kind) && !isSuperAdmin(auth)) return forbiddenSecrets();
        return runResourceOp(id, auth, "update", kind, namespace, name,
                () -> clusterHealthAgentService.updateResource(id, kind, namespace, name, body));
    }

    @DeleteMapping("/{id}/k8s/resource")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> deleteK8sResource(
            @PathVariable UUID id,
            @RequestParam String kind,
            @RequestParam(required = false) String namespace,
            @RequestParam String name,
            org.springframework.security.core.Authentication auth
    ) {
        if (isSecretKind(kind) && !isSuperAdmin(auth)) return forbiddenSecrets();
        return runResourceOp(id, auth, "delete", kind, namespace, name,
                () -> clusterHealthAgentService.deleteResource(id, kind, namespace, name));
    }

    public record K8sScaleRequest(String kind, String namespace, String name, Integer replicas) {}

    @PostMapping("/{id}/k8s/resource/scale")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> scaleK8sResource(
            @PathVariable UUID id,
            @RequestBody K8sScaleRequest req,
            org.springframework.security.core.Authentication auth
    ) {
        int replicas = req.replicas() == null ? -1 : req.replicas();
        return runResourceOp(id, auth, "scale", req.kind(), req.namespace(), req.name(),
                () -> clusterHealthAgentService.scaleResource(id, req.kind(), req.namespace(), req.name(), replicas));
    }

    public record K8sResourceRef(String kind, String namespace, String name, Boolean flag) {}

    @PostMapping("/{id}/k8s/resource/restart")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> restartK8sResource(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            org.springframework.security.core.Authentication auth
    ) {
        return runResourceOp(id, auth, "restart", req.kind(), req.namespace(), req.name(),
                () -> clusterHealthAgentService.restartResource(id, req.kind(), req.namespace(), req.name()));
    }

    @PostMapping("/{id}/k8s/resource/trigger")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> triggerK8sCronJob(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            org.springframework.security.core.Authentication auth
    ) {
        return runResourceOp(id, auth, "trigger", "cronjobs", req.namespace(), req.name(),
                () -> clusterHealthAgentService.triggerCronJob(id, req.namespace(), req.name()));
    }

    @PostMapping("/{id}/k8s/resource/suspend")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> suspendK8sCronJob(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            org.springframework.security.core.Authentication auth
    ) {
        boolean suspend = req.flag() == null || req.flag();
        return runResourceOp(id, auth, suspend ? "suspend" : "resume", "cronjobs", req.namespace(), req.name(),
                () -> clusterHealthAgentService.setCronJobSuspend(id, req.namespace(), req.name(), suspend));
    }

    @PostMapping("/{id}/k8s/resource/cordon")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceResponse> cordonK8sNode(
            @PathVariable UUID id,
            @RequestBody K8sResourceRef req,
            org.springframework.security.core.Authentication auth
    ) {
        boolean unschedulable = req.flag() == null || req.flag();
        return runResourceOp(id, auth, unschedulable ? "cordon" : "uncordon", "nodes", null, req.name(),
                () -> clusterHealthAgentService.setNodeUnschedulable(id, req.name(), unschedulable));
    }

    public record K8sExecTicketRequest(String namespace, String pod, String container) {}

    public record K8sExecTicketResponse(String ticket, String wsPath, int expiresInSeconds) {}

    /** Mints a single-use ticket for the exec WebSocket. SUPER_ADMIN only. */
    @PostMapping("/{id}/k8s/exec-ticket")
    public ResponseEntity<?> issueK8sExecTicket(
            @PathVariable UUID id,
            @RequestBody K8sExecTicketRequest req,
            org.springframework.security.core.Authentication auth
    ) {
        if (!isSuperAdmin(auth)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "Only SUPER_ADMIN can open a pod terminal."));
        }
        if (getClusterUseCase.getClusterById(id).isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        if (req.namespace() == null || req.namespace().isBlank() || req.pod() == null || req.pod().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("message", "namespace and pod are required."));
        }
        if (!agentSessionRegistry.isConnected(id)) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "a8s-agent is not connected."));
        }
        if (!agentSessionRegistry.supportsExec(id)) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "This agent connects over the legacy WebSocket tunnel. Upgrade a8s-agent to enable Exec."));
        }
        String ticket = execTicketService.issue(id, actor(auth), req.namespace(), req.pod(), req.container());
        return ResponseEntity.ok(new K8sExecTicketResponse(ticket, "/api/v1/clusters/exec/ws", 30));
    }

    @GetMapping("/{id}/k8s/workloads/{kind}/{namespace}/{name}/pods")
    public ResponseEntity<ClusterHealthAgentService.K8sResourceListResponse> getK8sWorkloadPods(
            @PathVariable UUID id,
            @PathVariable String kind,
            @PathVariable String namespace,
            @PathVariable String name
    ) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterHealthAgentService.fetchWorkloadPods(cluster.getId(), kind, namespace, name)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/{id}/agent-status")
    public ResponseEntity<AgentStatusResponse> getAgentStatus(@PathVariable UUID id) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(new AgentStatusResponse(
                        cluster.getId(),
                        cluster.getName(),
                        cluster.getStatus() != null ? cluster.getStatus().name() : "UNKNOWN",
                        agentSessionRegistry.isConnected(cluster.getId()),
                        cluster.getApiServerEndpoint(),
                        cluster.getDefaultIngressDomain(),
                        agentSessionRegistry.getLogs(cluster.getId())
                )))
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{id}/bootstrap")
    public ResponseEntity<AgentStatusResponse> startBootstrap(@PathVariable UUID id) {
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
                    boolean dispatched = agentWebSocketHandler.triggerBootstrap(id);
                    return ResponseEntity.status(dispatched ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT)
                            .body(new AgentStatusResponse(
                                    cluster.getId(),
                                    cluster.getName(),
                                    dispatched ? "BOOTSTRAPPING" : (cluster.getStatus() != null ? cluster.getStatus().name() : "UNKNOWN"),
                                    dispatched,
                                    cluster.getApiServerEndpoint(),
                                    cluster.getDefaultIngressDomain(),
                                    agentSessionRegistry.getLogs(cluster.getId())
                            ));
                })
                .orElse(ResponseEntity.notFound().build());
    }

    /** @param bridge whether to go through the bridge: AUTO, ON or OFF; without it the saved choice stays */
    @PostMapping("/{id}/argocd-agent/connect")
    public ResponseEntity<?> connectArgoCdAgent(@PathVariable UUID id, @RequestParam(required = false) String bridge) {
        if (bridge != null && !java.util.Set.of("AUTO", "ON", "OFF").contains(bridge)) {
            return ResponseEntity.badRequest().body(java.util.Map.of("message", "Choose AUTO, ON or OFF for the bridge."));
        }
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Cluster bootstrap adapter is not configured."));
        }
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> {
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

    @GetMapping("/kubernetes")
    public ResponseEntity<List<Map<String, Object>>> listKubernetesClusterAliases() {
        List<ClusterAggregate> all = getClusterUseCase.getAllClusters();
        List<Map<String, Object>> nodes = new java.util.ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            ClusterAggregate c = all.get(i);
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("nodeName", c.getName());
            node.put("clusterId", c.getId().toString());
            node.put("mode", "MANAGED".equalsIgnoreCase(c.getOwnershipType()) ? "A8S_MANAGED" : "CLIENT_BYOC");
            node.put("context", "cluster-" + c.getId());
            node.put("kubeconfigPath", "a8s-agent://" + c.getName());
            node.put("isDefault", i == 0 || "MANAGED".equalsIgnoreCase(c.getOwnershipType()));
            nodes.add(node);
        }
        return ResponseEntity.ok(nodes);
    }

    @GetMapping("/kubernetes/{alias}/health")
    public ResponseEntity<ClusterHealthAgentService.ClusterHealthResponse> getKubernetesAliasHealth(
            @PathVariable String alias
    ) {
        return resolveClusterByAlias(alias)
                .map(c -> ResponseEntity.ok(clusterHealthAgentService.fetchClusterHealth(c.getId())))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/kubernetes/{alias}/quotas")
    public ResponseEntity<List<Map<String, Object>>> getKubernetesAliasQuotas(@PathVariable String alias) {
        return resolveClusterByAlias(alias)
                .map(c -> {
                    if (!agentSessionRegistry.isConnected(c.getId())) {
                        return ResponseEntity.ok(List.<Map<String, Object>>of());
                    }
                    var resp = agentSessionRegistry.sendApiRequest(c.getId(), "GET", "/api/v1/resourcequotas", null, "application/json");
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        return ResponseEntity.ok(List.<Map<String, Object>>of());
                    }
                    try {
                        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                        var items = mapper.readTree(resp.body()).path("items");
                        List<Map<String, Object>> quotas = new java.util.ArrayList<>();
                        if (items.isArray()) {
                            for (var item : items) {
                                Map<String, Object> q = new LinkedHashMap<>();
                                q.put("namespace", item.path("metadata").path("namespace").asText(""));
                                q.put("name", item.path("metadata").path("name").asText(""));
                                q.put("hard", mapper.convertValue(item.path("status").path("hard"), Map.class));
                                q.put("used", mapper.convertValue(item.path("status").path("used"), Map.class));
                                quotas.add(q);
                            }
                        }
                        return ResponseEntity.ok(quotas);
                    } catch (Exception ex) {
                        return ResponseEntity.ok(List.<Map<String, Object>>of());
                    }
                })
                .orElse(ResponseEntity.notFound().build());
    }

    private java.util.Optional<ClusterAggregate> resolveClusterByAlias(String alias) {
        try {
            UUID id = UUID.fromString(alias);
            var byId = getClusterUseCase.getClusterById(id);
            if (byId.isPresent()) return byId;
        } catch (IllegalArgumentException ignored) {
            // Match by name below
        }
        return getClusterUseCase.getAllClusters().stream()
                .filter(c -> alias.equalsIgnoreCase(c.getName()))
                .findFirst();
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteCluster(
            @PathVariable UUID id,
            @RequestParam(value = "confirm", required = false) java.util.Set<String> confirmedTools,
            @RequestParam(value = "entryOnly", defaultValue = "false") boolean entryOnly
    ) {
        if (entryOnly) {
            deleteClusterUseCase.forgetCluster(id);
        } else {
            deleteClusterUseCase.deleteCluster(id, confirmedTools != null ? confirmedTools : java.util.Set.of());
        }
        return ResponseEntity.noContent().build();
    }

    private final java.util.concurrent.ConcurrentHashMap<UUID, java.util.List<String>> securityAddonLogs =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<UUID> securityAddonRunning =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void appendSecurityLog(UUID clusterId, String line) {
        if (clusterId == null || line == null) return;
        String stamped = "[" + java.time.Instant.now().toString().substring(11, 19) + "] " + line;
        securityAddonLogs
                .computeIfAbsent(clusterId, k -> java.util.Collections.synchronizedList(new java.util.ArrayList<>()))
                .add(stamped);
    }

    @GetMapping("/{id}/security-addons/logs")
    public ResponseEntity<Map<String, Object>> getClusterSecurityAddonLogs(@PathVariable UUID id) {
        var list = securityAddonLogs.get(id);
        List<String> snapshot;
        if (list == null) {
            snapshot = List.of();
        } else {
            synchronized (list) {
                snapshot = new java.util.ArrayList<>(list);
            }
        }
        return ResponseEntity.ok(Map.of(
                "clusterId", id.toString(),
                "running", securityAddonRunning.contains(id),
                "lines", snapshot
        ));
    }

    public record SecurityAddonInstallRequest(
            Boolean includeFalco,
            String runtimeAlertWebhookUrl,
            String callbackUrl,
            String callbackToken
    ) {}

    @PostMapping("/{id}/security-addons/install")
    public ResponseEntity<Map<String, Object>> installClusterSecurityAddons(
            @PathVariable UUID id,
            @RequestBody(required = false) SecurityAddonInstallRequest req
    ) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Cluster bootstrap adapter is not available."));
        }
        var clusterOpt = getClusterUseCase.getClusterById(id);
        if (clusterOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Cluster not found: " + id));
        }

        ClusterAggregate cluster = clusterOpt.get();
        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        if (!hasKubeconfig && !agentSessionRegistry.isConnected(cluster.getId())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "A8S Agent is currently offline for cluster '" + cluster.getName() + "'."));
        }

        boolean includeFalco = req != null && Boolean.TRUE.equals(req.includeFalco());
        String webhookUrl = req != null && req.runtimeAlertWebhookUrl() != null ? req.runtimeAlertWebhookUrl().trim() : "";
        String callbackUrl = req != null && req.callbackUrl() != null ? req.callbackUrl().trim() : "";
        String callbackToken = req != null && req.callbackToken() != null ? req.callbackToken().trim() : "";

        securityAddonLogs.put(cluster.getId(), java.util.Collections.synchronizedList(new java.util.ArrayList<>()));
        securityAddonRunning.add(cluster.getId());
        appendSecurityLog(cluster.getId(), "Dispatch accepted for '" + cluster.getName() + "' (Policy Engine" + (includeFalco ? " + Runtime Guard" : "") + ")");

        Thread.startVirtualThread(() -> {
            boolean success = false;
            String errorMessage = "";
            try {
                clusterBootstrapPort.installSecurityAddons(
                        cluster,
                        includeFalco,
                        webhookUrl,
                        line -> appendSecurityLog(cluster.getId(), line)
                );
                success = true;
            } catch (Exception ex) {
                errorMessage = ex.getMessage() != null ? ex.getMessage() : "Security add-on installation failed.";
                appendSecurityLog(cluster.getId(), "FAILED: " + errorMessage);
            } finally {
                securityAddonRunning.remove(cluster.getId());
            }

            postSecurityAddonCallback(
                    cluster.getId(),
                    "agent-report",
                    callbackUrl,
                    callbackToken,
                    success,
                    errorMessage
            );
        });

        return ResponseEntity.accepted().body(Map.of(
                "dispatched", true,
                "clusterId", cluster.getId().toString(),
                "clusterName", cluster.getName(),
                "includeFalco", includeFalco,
                "viaAgentTunnel", !hasKubeconfig
        ));
    }

    public record SecurityAddonUninstallRequest(
            Boolean removeKyverno,
            Boolean removeFalco,
            String callbackUrl,
            String callbackToken
    ) {}

    @PostMapping("/{id}/security-addons/uninstall")
    public ResponseEntity<Map<String, Object>> uninstallClusterSecurityAddons(
            @PathVariable UUID id,
            @RequestBody(required = false) SecurityAddonUninstallRequest req
    ) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Cluster bootstrap adapter is not available."));
        }
        var clusterOpt = getClusterUseCase.getClusterById(id);
        if (clusterOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "Cluster not found: " + id));
        }

        ClusterAggregate cluster = clusterOpt.get();
        boolean hasKubeconfig = cluster.getKubeconfigEncrypted() != null && !cluster.getKubeconfigEncrypted().isBlank();
        if (!hasKubeconfig && !agentSessionRegistry.isConnected(cluster.getId())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("message", "A8S Agent is currently offline for cluster '" + cluster.getName() + "'."));
        }

        boolean removeKyverno = req == null || req.removeKyverno() == null || Boolean.TRUE.equals(req.removeKyverno());
        boolean removeFalco = req == null || req.removeFalco() == null || Boolean.TRUE.equals(req.removeFalco());
        String callbackUrl = req != null && req.callbackUrl() != null ? req.callbackUrl().trim() : "";
        String callbackToken = req != null && req.callbackToken() != null ? req.callbackToken().trim() : "";

        securityAddonLogs.put(cluster.getId(), java.util.Collections.synchronizedList(new java.util.ArrayList<>()));
        securityAddonRunning.add(cluster.getId());
        appendSecurityLog(cluster.getId(), "Uninstall dispatched for '" + cluster.getName() + "'");

        Thread.startVirtualThread(() -> {
            boolean success = false;
            String errorMessage = "";
            try {
                clusterBootstrapPort.uninstallSecurityAddons(
                        cluster,
                        removeKyverno,
                        removeFalco,
                        line -> appendSecurityLog(cluster.getId(), line)
                );
                success = true;
            } catch (Exception ex) {
                errorMessage = ex.getMessage() != null ? ex.getMessage() : "Security add-on uninstallation failed.";
                appendSecurityLog(cluster.getId(), "FAILED: " + errorMessage);
            } finally {
                securityAddonRunning.remove(cluster.getId());
            }

            postSecurityAddonCallback(
                    cluster.getId(),
                    "agent-uninstall-report",
                    callbackUrl,
                    callbackToken,
                    success,
                    errorMessage
            );
        });

        return ResponseEntity.accepted().body(Map.of(
                "uninstalling", true,
                "clusterId", cluster.getId().toString(),
                "clusterName", cluster.getName(),
                "removeKyverno", removeKyverno,
                "removeFalco", removeFalco
        ));
    }

    @org.springframework.beans.factory.annotation.Value("${a8s.security-scanner.base-url:http://localhost:20274}")
    private String securityScannerBaseUrl;

    @org.springframework.beans.factory.annotation.Value("${a8s.runtime-security.webhook-token:}")
    private String securityWebhookToken;

    @GetMapping("/{id}/security-addons/health")
    public ResponseEntity<Map<String, Object>> getClusterSecurityAddonsHealth(@PathVariable UUID id) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Cluster bootstrap adapter is not available."));
        }
        return getClusterUseCase.getClusterById(id)
                .map(cluster -> ResponseEntity.ok(clusterBootstrapPort.inspectSecurityAddonsHealth(cluster)))
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{id}/security-addons/sync-policies")
    public ResponseEntity<Map<String, Object>> syncClusterPolicyReports(@PathVariable UUID id) {
        if (clusterBootstrapPort == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Cluster bootstrap adapter is not available."));
        }
        var clusterOpt = getClusterUseCase.getClusterById(id);
        if (clusterOpt.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        ClusterAggregate cluster = clusterOpt.get();
        List<Map<String, Object>> reports = clusterBootstrapPort.fetchKyvernoPolicyReports(cluster);
        int posted = postPolicyReportsToScanner(reports);
        return ResponseEntity.ok(Map.of(
                "clusterId", cluster.getId().toString(),
                "clusterName", cluster.getName(),
                "reportsFound", reports.size(),
                "reportsSynced", posted
        ));
    }

    private void postSecurityAddonCallback(
            UUID clusterId,
            String actionPath,
            String externalCallbackUrl,
            String callbackToken,
            boolean success,
            String errorMessage
    ) {
        var list = securityAddonLogs.get(clusterId);
        List<String> logSnapshot = list == null ? List.of() : new java.util.ArrayList<>(list);
        String payload;
        try {
            payload = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                    Map.of("success", success, "errorMessage", errorMessage == null ? "" : errorMessage, "logs", logSnapshot)
            );
        } catch (Exception ex) {
            K8S_AUDIT.warn("Failed to serialize security add-on callback payload: {}", ex.getMessage());
            return;
        }

        String internalBase = securityScannerBaseUrl != null && !securityScannerBaseUrl.isBlank()
                ? securityScannerBaseUrl.replaceAll("/+$", "")
                : "http://localhost:20274";
        String directUrl = internalBase + "/api/v1/security/cluster-addons/" + clusterId + "/" + actionPath;
        String effectiveToken = (callbackToken != null && !callbackToken.isBlank())
                ? callbackToken
                : (securityWebhookToken != null ? securityWebhookToken : "");

        List<String> candidates = new java.util.ArrayList<>();
        candidates.add(directUrl);
        if (externalCallbackUrl != null && !externalCallbackUrl.isBlank() && !externalCallbackUrl.equals(directUrl)) {
            candidates.add(externalCallbackUrl);
        }

        var http = java.net.http.HttpClient.newHttpClient();
        for (String target : candidates) {
            try {
                var builder = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(target))
                        .timeout(java.time.Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload));
                if (!effectiveToken.isBlank()) {
                    builder.header("X-A8S-Runtime-Token", effectiveToken);
                }
                var resp = http.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.discarding());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    return;
                }
                K8S_AUDIT.warn("Security add-on callback to {} returned HTTP {}", target, resp.statusCode());
            } catch (Exception cbEx) {
                K8S_AUDIT.warn("Failed to post security add-on callback to {}: {}", target, cbEx.getMessage());
            }
        }
    }

    private int postPolicyReportsToScanner(List<Map<String, Object>> reports) {
        if (reports == null || reports.isEmpty()) return 0;
        String base = securityScannerBaseUrl != null && !securityScannerBaseUrl.isBlank()
                ? securityScannerBaseUrl.replaceAll("/+$", "")
                : "http://localhost:20274";
        String endpoint = base + "/api/v1/security/policy-reports/webhook";
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var client = java.net.http.HttpClient.newHttpClient();
        int posted = 0;
        for (Map<String, Object> report : reports) {
            try {
                String json = mapper.writeValueAsString(report);
                var reqBuilder = java.net.http.HttpRequest.newBuilder()
                        .uri(java.net.URI.create(endpoint))
                        .timeout(java.time.Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json));
                if (securityWebhookToken != null && !securityWebhookToken.isBlank()) {
                    reqBuilder.header("X-A8S-Runtime-Token", securityWebhookToken);
                }
                var resp = client.send(reqBuilder.build(), java.net.http.HttpResponse.BodyHandlers.discarding());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    posted++;
                }
            } catch (Exception ex) {
                K8S_AUDIT.warn("Failed posting policy report to {}: {}", endpoint, ex.getMessage());
            }
        }
        return posted;
    }
}

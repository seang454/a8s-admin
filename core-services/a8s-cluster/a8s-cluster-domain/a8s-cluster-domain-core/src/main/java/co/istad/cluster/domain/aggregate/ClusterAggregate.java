package co.istad.cluster.domain.aggregate;

import co.istad.a8scommoncore.domain.AggregateRoot;
import co.istad.cluster.domain.command.ActivateClusterCommand;
import co.istad.cluster.domain.command.CreateClusterCommand;
import co.istad.cluster.domain.command.DegradeClusterCommand;
import co.istad.cluster.domain.enums.ClusterEnvironment;
import co.istad.cluster.domain.enums.ClusterProvider;
import co.istad.cluster.domain.enums.ClusterStatus;
import co.istad.cluster.domain.enums.StorageProvider;
import co.istad.cluster.domain.event.ClusterActivatedEvent;
import co.istad.cluster.domain.event.ClusterCreatedEvent;
import co.istad.cluster.domain.event.ClusterDegradedEvent;
import lombok.*;
import lombok.experimental.SuperBuilder;
import lombok.extern.slf4j.Slf4j;
import org.axonframework.commandhandling.CommandHandler;
import org.axonframework.eventsourcing.EventSourcingHandler;
import org.axonframework.modelling.command.AggregateIdentifier;
import org.axonframework.modelling.command.AggregateLifecycle;
import org.axonframework.spring.stereotype.Aggregate;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Aggregate
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@Slf4j
public class ClusterAggregate extends AggregateRoot<UUID> {

    @AggregateIdentifier
    private UUID id;

    private UUID workspaceId;
    private String name;
    private ClusterProvider provider;
    private ClusterStatus status;
    private ClusterEnvironment environment;
    private String apiServerEndpoint;
    private String kubeconfigEncrypted;
    private String defaultIngressDomain;
    private StorageProvider storageProvider;
    private String spokeMetricsMode;
    /** Where central monitoring reaches this cluster over gRPC; null for clusters that send their metrics. */
    private String metricsHost;
    private Integer metricsPort;
    /** The exact address an admin decided about, so a changed one needs a new decision. */
    private String metricsApprovedAddress;
    private String metricsRefusedAddress;
    /** Why the check failed and for which address, as "REASON host:port". */
    private String metricsProblem;
    private String connectionMode;
    private String ownershipType;
    private String planTierTag;
    private String agentToken;
    private String argocdAgentStatus;
    /** Whether this cluster reaches Argo CD and Harbor through the bridge: AUTO (also when null), ON or OFF. */
    private String bridgeMode;
    private Instant argocdAgentConnectedAt;
    private Instant createdAt;

    @CommandHandler
    public ClusterAggregate(CreateClusterCommand command) {
        log.info("Handling CreateClusterCommand for cluster ID: {}", command.clusterId());
        Objects.requireNonNull(command.workspaceId(), "Workspace ID required");
        Objects.requireNonNull(command.name(), "Cluster name required");

        UUID cid = command.clusterId() != null ? command.clusterId() : UUID.randomUUID();

        ClusterCreatedEvent event = ClusterCreatedEvent.builder()
                .clusterId(cid)
                .workspaceId(command.workspaceId())
                .name(command.name())
                .provider(command.provider() != null ? command.provider() : ClusterProvider.K3S)
                .environment(command.environment() != null ? command.environment() : ClusterEnvironment.DEV)
                .status(ClusterStatus.ACTIVE)
                .apiServerEndpoint(command.apiServerEndpoint())
                .kubeconfigEncrypted(command.kubeconfigEncrypted())
                .defaultIngressDomain(command.defaultIngressDomain())
                .createdAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @CommandHandler
    public void handle(ActivateClusterCommand command) {
        log.info("Handling ActivateClusterCommand for cluster ID: {}", command.clusterId());

        ClusterActivatedEvent event = ClusterActivatedEvent.builder()
                .clusterId(this.id)
                .activatedAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @CommandHandler
    public void handle(DegradeClusterCommand command) {
        log.info("Handling DegradeClusterCommand for cluster ID: {}", command.clusterId());

        ClusterDegradedEvent event = ClusterDegradedEvent.builder()
                .clusterId(this.id)
                .reason(command.reason())
                .degradedAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @EventSourcingHandler
    public void on(ClusterCreatedEvent event) {
        this.id = event.clusterId();
        this.workspaceId = event.workspaceId();
        this.name = event.name();
        this.provider = event.provider();
        this.environment = event.environment();
        this.status = event.status();
        this.apiServerEndpoint = event.apiServerEndpoint();
        this.kubeconfigEncrypted = event.kubeconfigEncrypted();
        this.defaultIngressDomain = event.defaultIngressDomain();
        this.createdAt = event.createdAt();
    }

    @EventSourcingHandler
    public void on(ClusterActivatedEvent event) {
        this.status = ClusterStatus.ACTIVE;
    }

    @EventSourcingHandler
    public void on(ClusterDegradedEvent event) {
        this.status = ClusterStatus.DEGRADED;
    }

    public static ClusterAggregate createNew(
            UUID workspaceId,
            String name,
            ClusterProvider provider,
            ClusterEnvironment environment,
            String endpoint,
            String kubeconfig,
            String ingressDomain,
            StorageProvider storageProvider
    ) {
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setWorkspaceId(Objects.requireNonNull(workspaceId, "Workspace ID required"));
        cluster.setName(Objects.requireNonNull(name, "Cluster name required"));
        cluster.setProvider(provider != null ? provider : ClusterProvider.K3S);
        cluster.setEnvironment(environment != null ? environment : ClusterEnvironment.DEV);
        cluster.setStatus(ClusterStatus.PENDING);
        cluster.setApiServerEndpoint(endpoint);
        cluster.setKubeconfigEncrypted(kubeconfig);
        cluster.setDefaultIngressDomain(ingressDomain);
        cluster.setStorageProvider(storageProvider != null ? storageProvider : StorageProvider.LOCAL_STORAGE);
        cluster.setConnectionMode("KUBECONFIG");
        cluster.setOwnershipType("BYOC");
        cluster.setCreatedAt(Instant.now());
        return cluster;
    }

    public static ClusterAggregate createPendingAgentCluster(
            UUID workspaceId,
            String name,
            ClusterProvider provider,
            ClusterEnvironment environment,
            String ingressDomain,
            StorageProvider storageProvider,
            String agentToken
    ) {
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setWorkspaceId(Objects.requireNonNull(workspaceId, "Workspace ID required"));
        cluster.setName(Objects.requireNonNull(name, "Cluster name required"));
        cluster.setProvider(provider != null ? provider : ClusterProvider.BYOK);
        cluster.setEnvironment(environment != null ? environment : ClusterEnvironment.PRODUCTION);
        cluster.setStatus(ClusterStatus.PENDING);
        cluster.setApiServerEndpoint("https://kubernetes.default.svc");
        cluster.setDefaultIngressDomain(ingressDomain);
        cluster.setStorageProvider(storageProvider != null ? storageProvider : StorageProvider.LOCAL_STORAGE);
        cluster.setConnectionMode("AGENT");
        cluster.setOwnershipType("BYOC");
        cluster.setAgentToken(Objects.requireNonNull(agentToken, "Agent token required"));
        cluster.setCreatedAt(Instant.now());
        return cluster;
    }

    /** Where central monitoring connects over gRPC, or null. */
    public String metricsAddress() {
        if (metricsHost == null || metricsHost.isBlank()) return null;
        return metricsHost + ":" + (metricsPort != null ? metricsPort : 30901);
    }

    /** Central monitoring trusts what a listed cluster sends, so customers' clusters need an admin's approval. */
    public boolean metricsApproved() {
        String address = metricsAddress();
        return address != null && ("MANAGED".equalsIgnoreCase(ownershipType)
                || address.equals(metricsApprovedAddress) && metricsProblemNow() == null);
    }

    public boolean metricsRefused() {
        String address = metricsAddress();
        return address != null && !metricsApproved() && address.equals(metricsRefusedAddress);
    }

    public void decideMetrics(boolean approve) {
        metricsApprovedAddress = approve ? metricsAddress() : null;
        metricsRefusedAddress = approve ? null : metricsAddress();
        metricsProblem = null;
    }

    /** Another cluster's ID answers at the address: a typing mistake, or someone posing as another customer. */
    public static final String WRONG_CLUSTER = "WRONG_CLUSTER";
    /** Something answers without saying which cluster it is, which happens before the setup has finished. */
    public static final String NO_CLUSTER_ID = "NO_CLUSTER_ID";

    public void reportMetricsProblem(String reason) {
        metricsProblem = reason + " " + metricsAddress();
    }

    /** @return WRONG_CLUSTER, NO_CLUSTER_ID, or null when nothing is known against the current address */
    public String metricsProblemNow() {
        String end = " " + metricsAddress();
        return metricsProblem != null && metricsProblem.endsWith(end)
                ? metricsProblem.substring(0, metricsProblem.length() - end.length()) : null;
    }

    public void markConnected() {
        this.status = ClusterStatus.CONNECTED;
    }

    public void markBootstrapping() {
        this.status = ClusterStatus.BOOTSTRAPPING;
    }

    public void pauseDueToConflict(String conflictDetails) {
        log.warn("Cluster {} paused due to conflict: {}", this.id, conflictDetails);
        this.status = ClusterStatus.CONFLICT_PAUSED;
    }

    public void markActive() {
        this.status = ClusterStatus.ACTIVE;
    }

    public void markDegraded() {
        this.status = ClusterStatus.DEGRADED;
    }

    public void markDeleting() {
        this.status = ClusterStatus.DELETING;
    }

    /** Removal stopped with things left over; the cluster stays so it can be tried again. */
    public void markCleanupFailed() {
        this.status = ClusterStatus.CLEANUP_FAILED;
    }

    public void markDecommissioned() {
        this.status = ClusterStatus.DECOMMISSIONED;
    }
}

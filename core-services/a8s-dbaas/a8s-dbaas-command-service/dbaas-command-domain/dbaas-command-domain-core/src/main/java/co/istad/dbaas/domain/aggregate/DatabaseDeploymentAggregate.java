package co.istad.dbaas.domain.aggregate;

import co.istad.a8scommoncore.domain.AggregateRoot;
import co.istad.dbaas.domain.command.DeployDatabaseCommand;
import co.istad.dbaas.domain.command.TerminateDatabaseCommand;
import co.istad.dbaas.domain.enums.DatabaseEngine;
import co.istad.dbaas.domain.enums.DatabaseStatus;
import co.istad.dbaas.domain.enums.DatabaseTopology;
import co.istad.dbaas.domain.enums.ResourceProfile;
import co.istad.dbaas.domain.event.DatabaseDeployedEvent;
import co.istad.dbaas.domain.event.DatabaseTerminatedEvent;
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

@Aggregate(snapshotTriggerDefinition = "dbaasSnapshotTriggerDefinition")
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
@Slf4j
public class DatabaseDeploymentAggregate extends AggregateRoot<UUID> {

    @AggregateIdentifier
    private UUID id;

    private UUID workspaceId;
    private String name;
    private DatabaseEngine engine;
    private String engineVersion;
    private DatabaseTopology topology;
    private ResourceProfile profile;
    private DatabaseStatus status;
    private String storageSize;

    @CommandHandler
    public DatabaseDeploymentAggregate(DeployDatabaseCommand command) {
        log.info("Handling DeployDatabaseCommand for database ID: {}", command.deploymentId());
        Objects.requireNonNull(command.workspaceId(), "Workspace ID required");
        Objects.requireNonNull(command.name(), "Database name required");
        Objects.requireNonNull(command.engine(), "Database engine required");

        UUID deployId = command.deploymentId() != null ? command.deploymentId() : UUID.randomUUID();

        DatabaseDeployedEvent event = DatabaseDeployedEvent.builder()
                .deploymentId(deployId)
                .workspaceId(command.workspaceId())
                .name(command.name())
                .engine(command.engine())
                .version(command.version() != null ? command.version() : "latest")
                .topology(command.topology() != null ? command.topology() : DatabaseTopology.STANDALONE)
                .profile(command.profile() != null ? command.profile() : ResourceProfile.DEV_SHARED)
                .storageSize(command.storageSize() != null ? command.storageSize() : "10Gi")
                // Only the cluster can say whether it runs.
                .status(DatabaseStatus.PROVISIONING)
                .deployedAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @CommandHandler
    public void handle(TerminateDatabaseCommand command) {
        log.info("Handling TerminateDatabaseCommand for database ID: {}", command.deploymentId());

        DatabaseTerminatedEvent event = DatabaseTerminatedEvent.builder()
                .deploymentId(this.id)
                .terminatedAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @EventSourcingHandler
    public void on(DatabaseDeployedEvent event) {
        this.id = event.deploymentId();
        this.workspaceId = event.workspaceId();
        this.name = event.name();
        this.engine = event.engine();
        this.engineVersion = event.version();
        this.topology = event.topology();
        this.profile = event.profile();
        this.storageSize = event.storageSize();
        this.status = event.status();
    }

    @EventSourcingHandler
    public void on(DatabaseTerminatedEvent event) {
        this.status = DatabaseStatus.TERMINATED;
    }

    public static DatabaseDeploymentAggregate createNew(
            UUID workspaceId,
            String name,
            DatabaseEngine engine,
            String version,
            DatabaseTopology topology,
            ResourceProfile profile,
            String storageSize
    ) {
        DatabaseDeploymentAggregate db = new DatabaseDeploymentAggregate();
        db.setId(UUID.randomUUID());
        db.setWorkspaceId(Objects.requireNonNull(workspaceId, "Workspace ID required"));
        db.setName(Objects.requireNonNull(name, "Database name required"));
        db.setEngine(Objects.requireNonNull(engine, "Database engine required"));
        db.setEngineVersion(version != null ? version : "latest");
        db.setTopology(topology != null ? topology : DatabaseTopology.STANDALONE);
        db.setProfile(profile != null ? profile : ResourceProfile.DEV_SHARED);
        db.setStorageSize(storageSize != null ? storageSize : "10Gi");
        db.setStatus(DatabaseStatus.PROVISIONING);
        return db;
    }

    public void markReady() {
        this.status = DatabaseStatus.RUNNING;
    }

    public void markFailed() {
        this.status = DatabaseStatus.FAILED;
    }
}

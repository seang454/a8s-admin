package co.istad.workspace.domain.aggregate;

import co.istad.a8scommoncore.domain.AggregateRoot;
import co.istad.workspace.domain.command.CreateProjectCommand;
import co.istad.workspace.domain.command.DeleteProjectCommand;
import co.istad.workspace.domain.command.UpdateProjectStatusCommand;
import co.istad.workspace.domain.event.ProjectCreatedEvent;
import co.istad.workspace.domain.event.ProjectDeletedEvent;
import co.istad.workspace.domain.event.ProjectStatusUpdatedEvent;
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
public class ProjectAggregate extends AggregateRoot<UUID> {

    @AggregateIdentifier
    private UUID id;

    private UUID workspaceId;
    private UUID userUuid;
    private String name;
    private String architectureType;
    private String repoUrl;
    private String repoFullName;
    private String repoProvider;
    private String branch;
    private String framework;
    private Integer appPort;
    private String status;
    private String deployUrl;
    private boolean autoDeployEnabled;
    private String servicesConfigJson;
    private Instant createdAt;
    private Instant updatedAt;

    @CommandHandler
    public ProjectAggregate(CreateProjectCommand command) {
        log.info("Handling CreateProjectCommand for project ID: {}", command.projectId());
        Objects.requireNonNull(command.workspaceId(), "Workspace ID required");
        Objects.requireNonNull(command.userUuid(), "User UUID required");
        Objects.requireNonNull(command.name(), "Project name required");

        UUID pId = command.projectId() != null ? command.projectId() : UUID.randomUUID();

        ProjectCreatedEvent event = ProjectCreatedEvent.builder()
                .projectId(pId)
                .workspaceId(command.workspaceId())
                .userUuid(command.userUuid())
                .name(command.name())
                .architectureType(command.architectureType() != null ? command.architectureType() : "MICROSERVICE")
                .repoUrl(command.repoUrl())
                .repoFullName(command.repoFullName())
                .repoProvider("github")
                .branch(command.branch() != null ? command.branch() : "main")
                .framework(command.framework())
                .appPort(command.appPort() != null ? command.appPort() : 8080)
                .status("INITIALIZING")
                .createdAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @CommandHandler
    public void handle(UpdateProjectStatusCommand command) {
        log.info("Handling UpdateProjectStatusCommand for project ID: {}", command.projectId());
        Objects.requireNonNull(command.status(), "Status required");

        ProjectStatusUpdatedEvent event = ProjectStatusUpdatedEvent.builder()
                .projectId(this.id)
                .status(command.status())
                .deployUrl(command.deployUrl())
                .updatedAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @CommandHandler
    public void handle(DeleteProjectCommand command) {
        log.info("Handling DeleteProjectCommand for project ID: {}", command.projectId());
        AggregateLifecycle.apply(ProjectDeletedEvent.builder()
                .projectId(this.id)
                .deletedAt(Instant.now())
                .build());
    }

    @EventSourcingHandler
    public void on(ProjectCreatedEvent event) {
        this.id = event.projectId();
        this.workspaceId = event.workspaceId();
        this.userUuid = event.userUuid();
        this.name = event.name();
        this.architectureType = event.architectureType();
        this.repoUrl = event.repoUrl();
        this.repoFullName = event.repoFullName();
        this.repoProvider = event.repoProvider();
        this.branch = event.branch();
        this.framework = event.framework();
        this.appPort = event.appPort();
        this.status = event.status();
        this.autoDeployEnabled = false;
        this.createdAt = event.createdAt();
        this.updatedAt = event.createdAt();
    }

    @EventSourcingHandler
    public void on(ProjectStatusUpdatedEvent event) {
        this.status = event.status();
        if (event.deployUrl() != null) {
            this.deployUrl = event.deployUrl();
        }
        this.updatedAt = event.updatedAt();
    }

    @EventSourcingHandler
    public void on(ProjectDeletedEvent event) {
        AggregateLifecycle.markDeleted();
    }

    public static ProjectAggregate createNew(
            UUID workspaceId,
            UUID userUuid,
            String name,
            String architectureType,
            String repoUrl,
            String repoFullName,
            String branch,
            String framework,
            Integer appPort
    ) {
        ProjectAggregate p = new ProjectAggregate();
        p.setId(UUID.randomUUID());
        p.setWorkspaceId(Objects.requireNonNull(workspaceId, "Workspace ID required"));
        p.setUserUuid(Objects.requireNonNull(userUuid, "User UUID required"));
        p.setName(Objects.requireNonNull(name, "Project name required"));
        p.setArchitectureType(architectureType != null ? architectureType : "MICROSERVICE");
        p.setRepoUrl(repoUrl);
        p.setRepoFullName(repoFullName);
        p.setRepoProvider("github");
        p.setBranch(branch != null ? branch : "main");
        p.setFramework(framework);
        p.setAppPort(appPort != null ? appPort : 8080);
        p.setStatus("INITIALIZING");
        p.setAutoDeployEnabled(false);
        p.setCreatedAt(Instant.now());
        p.setUpdatedAt(Instant.now());
        return p;
    }
}

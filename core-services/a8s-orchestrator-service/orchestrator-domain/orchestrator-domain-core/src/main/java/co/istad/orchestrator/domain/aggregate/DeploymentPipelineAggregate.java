package co.istad.orchestrator.domain.aggregate;

import co.istad.a8scommoncore.domain.AggregateRoot;
import co.istad.orchestrator.domain.command.CompletePipelineCommand;
import co.istad.orchestrator.domain.command.FailPipelineCommand;
import co.istad.orchestrator.domain.command.TriggerPipelineCommand;
import co.istad.orchestrator.domain.enums.PipelineStage;
import co.istad.orchestrator.domain.enums.PipelineStatus;
import co.istad.orchestrator.domain.event.PipelineCompletedEvent;
import co.istad.orchestrator.domain.event.PipelineFailedEvent;
import co.istad.orchestrator.domain.event.PipelineTriggeredEvent;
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
public class DeploymentPipelineAggregate extends AggregateRoot<UUID> {

    @AggregateIdentifier
    private UUID id;

    private UUID projectId;
    private UUID clusterId;
    private String pipelineName;
    private String gitCommitHash;
    private String containerImageTag;
    private PipelineStage currentStage;
    private PipelineStatus status;
    private String argoAppSyncStatus;
    private String jenkinsJobName;
    private Integer queueItemId;
    private Integer buildNumber;
    private String errorMessage;
    private Instant startedAt;
    private Instant createdAt;
    private Instant updatedAt;

    @CommandHandler
    public DeploymentPipelineAggregate(TriggerPipelineCommand command) {
        log.info("Handling TriggerPipelineCommand for pipeline ID: {}", command.pipelineId());
        Objects.requireNonNull(command.projectId(), "Project ID required");
        Objects.requireNonNull(command.clusterId(), "Cluster ID required");
        Objects.requireNonNull(command.pipelineName(), "Pipeline name required");

        UUID pipeId = command.pipelineId() != null ? command.pipelineId() : UUID.randomUUID();

        PipelineTriggeredEvent event = PipelineTriggeredEvent.builder()
                .pipelineId(pipeId)
                .projectId(command.projectId())
                .clusterId(command.clusterId())
                .pipelineName(command.pipelineName())
                .gitCommitHash(command.gitCommitHash())
                .currentStage(PipelineStage.CLONE)
                .status(PipelineStatus.RUNNING)
                .triggeredAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @CommandHandler
    public void handle(CompletePipelineCommand command) {
        log.info("Handling CompletePipelineCommand for pipeline ID: {}", command.pipelineId());

        PipelineCompletedEvent event = PipelineCompletedEvent.builder()
                .pipelineId(this.id)
                .completedAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @CommandHandler
    public void handle(FailPipelineCommand command) {
        log.info("Handling FailPipelineCommand for pipeline ID: {}", command.pipelineId());

        PipelineFailedEvent event = PipelineFailedEvent.builder()
                .pipelineId(this.id)
                .reason(command.reason())
                .failedAt(Instant.now())
                .build();

        AggregateLifecycle.apply(event);
    }

    @EventSourcingHandler
    public void on(PipelineTriggeredEvent event) {
        this.id = event.pipelineId();
        this.projectId = event.projectId();
        this.clusterId = event.clusterId();
        this.pipelineName = event.pipelineName();
        this.gitCommitHash = event.gitCommitHash();
        this.currentStage = event.currentStage();
        this.status = event.status();
        this.startedAt = event.triggeredAt();
    }

    @EventSourcingHandler
    public void on(PipelineCompletedEvent event) {
        this.status = PipelineStatus.SUCCESS;
        this.currentStage = PipelineStage.HEALTH_CHECK;
    }

    @EventSourcingHandler
    public void on(PipelineFailedEvent event) {
        this.status = PipelineStatus.FAILED;
    }

    public static DeploymentPipelineAggregate triggerPipeline(
            UUID projectId, UUID clusterId, String pipelineName, String gitCommitHash
    ) {
        DeploymentPipelineAggregate pipe = new DeploymentPipelineAggregate();
        pipe.setId(UUID.randomUUID());
        pipe.setProjectId(Objects.requireNonNull(projectId, "Project ID required"));
        pipe.setClusterId(Objects.requireNonNull(clusterId, "Cluster ID required"));
        pipe.setPipelineName(Objects.requireNonNull(pipelineName, "Pipeline name required"));
        pipe.setGitCommitHash(gitCommitHash);
        pipe.setCurrentStage(PipelineStage.CLONE);
        pipe.setStatus(PipelineStatus.RUNNING);
        pipe.setStartedAt(Instant.now());
        return pipe;
    }

    public void advanceStage(PipelineStage nextStage) {
        this.currentStage = nextStage;
    }

    public void complete() {
        this.status = PipelineStatus.SUCCESS;
        this.currentStage = PipelineStage.HEALTH_CHECK;
    }

    public void fail() {
        this.status = PipelineStatus.FAILED;
    }
}

package co.istad.workspace.application.listener;

import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.domain.event.*;
import co.istad.workspace.service.port.output.ProjectRepositoryPort;
import co.istad.workspace.service.port.output.WorkspaceEventPublisherPort;
import co.istad.workspace.service.port.output.WorkspaceRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.axonframework.config.ProcessingGroup;
import org.axonframework.eventhandling.EventHandler;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
@RequiredArgsConstructor
@Slf4j
@ProcessingGroup("workspace-group")
public class WorkspaceProjection {

    private final WorkspaceRepositoryPort workspaceRepositoryPort;
    private final ProjectRepositoryPort projectRepositoryPort;
    private final WorkspaceEventPublisherPort workspaceEventPublisherPort;

    @EventHandler
    public void on(WorkspaceCreatedEvent event) {
        log.info("Projection handling WorkspaceCreatedEvent for workspace ID: {}", event.workspaceId());

        WorkspaceAggregate aggregate = WorkspaceAggregate.builder()
                .id(event.workspaceId())
                .userUuid(event.userUuid())
                .name(event.name())
                .namespace(event.namespace())
                .planTier(event.planTier())
                .subscriptionStatus(event.subscriptionStatus())
                .resourceQuota(event.resourceQuota())
                .createdAt(event.createdAt())
                .updatedAt(event.createdAt())
                .isDeleted(false)
                .build();

        WorkspaceAggregate saved = workspaceRepositoryPort.save(aggregate);

        if (workspaceEventPublisherPort != null) {
            workspaceEventPublisherPort.publishWorkspaceCreated(saved);
        }
    }

    @EventHandler
    public void on(WorkspaceQuotaUpdatedEvent event) {
        log.info("Projection handling WorkspaceQuotaUpdatedEvent for workspace ID: {}", event.workspaceId());

        workspaceRepositoryPort.findById(event.workspaceId()).ifPresent(workspace -> {
            workspace.setResourceQuota(event.resourceQuota());
            workspace.setUpdatedAt(event.updatedAt());
            workspaceRepositoryPort.save(workspace);
        });
    }

    @EventHandler
    public void on(WorkspaceDeletedEvent event) {
        log.info("Projection handling WorkspaceDeletedEvent for workspace ID: {}", event.workspaceId());

        workspaceRepositoryPort.findById(event.workspaceId()).ifPresent(workspace -> {
            workspace.setDeleted(true);
            workspace.setUpdatedAt(event.deletedAt());
            workspaceRepositoryPort.save(workspace);
        });
    }

    @EventHandler
    public void on(ProjectCreatedEvent event) {
        log.info("Projection handling ProjectCreatedEvent for project ID: {}", event.projectId());

        ProjectAggregate aggregate = ProjectAggregate.builder()
                .id(event.projectId())
                .workspaceId(event.workspaceId())
                .userUuid(event.userUuid())
                .name(event.name())
                .architectureType(event.architectureType())
                .repoUrl(event.repoUrl())
                .repoFullName(event.repoFullName())
                .repoProvider(event.repoProvider())
                .branch(event.branch())
                .framework(event.framework())
                .appPort(event.appPort())
                .status(event.status())
                .autoDeployEnabled(false)
                .createdAt(event.createdAt())
                .updatedAt(event.createdAt())
                .build();

        if (projectRepositoryPort != null) {
            projectRepositoryPort.findById(event.projectId()).ifPresent(existing -> {
                if (existing.getServicesConfigJson() != null && !existing.getServicesConfigJson().isBlank()) {
                    aggregate.setServicesConfigJson(existing.getServicesConfigJson());
                }
                if (existing.getDeployUrl() != null && !existing.getDeployUrl().isBlank()) {
                    aggregate.setDeployUrl(existing.getDeployUrl());
                }
                if (existing.isAutoDeployEnabled()) {
                    aggregate.setAutoDeployEnabled(true);
                }
            });
            projectRepositoryPort.save(aggregate);
        }
    }

    @EventHandler
    public void on(ProjectStatusUpdatedEvent event) {
        log.info("Projection handling ProjectStatusUpdatedEvent for project ID: {}", event.projectId());

        if (projectRepositoryPort != null) {
            projectRepositoryPort.findById(event.projectId()).ifPresent(project -> {
                project.setStatus(event.status());
                if (event.deployUrl() != null) {
                    project.setDeployUrl(event.deployUrl());
                }
                project.setUpdatedAt(event.updatedAt());
                projectRepositoryPort.save(project);
            });
        }
    }

    @EventHandler
    public void on(ProjectDeletedEvent event) {
        log.info("Projection handling ProjectDeletedEvent for project ID: {}", event.projectId());
        if (projectRepositoryPort != null) {
            projectRepositoryPort.deleteById(event.projectId());
        }
    }
}

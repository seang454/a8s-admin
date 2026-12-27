package co.istad.orchestrator.message.publisher;

import co.istad.a8scommonevents.A8sEvent;
import co.istad.a8scommonevents.A8sKafkaTopics;
import co.istad.orchestrator.domain.aggregate.DeploymentPipelineAggregate;
import co.istad.orchestrator.service.port.output.PipelineEventPublisherPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class DeploymentPipelineEventKafkaPublisher implements PipelineEventPublisherPort {

    private final KafkaTemplate<String, Object> kafkaTemplate;

    @Override
    public void publishPipelineTriggered(DeploymentPipelineAggregate pipeline) {
        A8sEvent<DeploymentPipelineAggregate> event = new A8sEvent<>("PIPELINE_TRIGGERED", pipeline.getId(), pipeline);
        log.info("Publishing PIPELINE_TRIGGERED event for pipeline ID: {}", pipeline.getId());
        kafkaTemplate.send(A8sKafkaTopics.ORCHESTRATOR_EVENTS, pipeline.getId().toString(), event);
    }

    @Override
    public void publishPipelineCompleted(DeploymentPipelineAggregate pipeline) {
        A8sEvent<DeploymentPipelineAggregate> event = new A8sEvent<>("PIPELINE_COMPLETED", pipeline.getId(), pipeline);
        log.info("Publishing PIPELINE_COMPLETED event for pipeline ID: {}", pipeline.getId());
        kafkaTemplate.send(A8sKafkaTopics.ORCHESTRATOR_EVENTS, pipeline.getId().toString(), event);
    }

    @Override
    public void publishProjectCleanupFailed(UUID projectId, String ownerId, String projectName, String reason) {
        A8sEvent<Map<String, String>> event = new A8sEvent<>("PROJECT_CLEANUP_FAILED", projectId, Map.of(
                "userId", ownerId != null ? ownerId : "",
                "projectName", projectName != null ? projectName : "",
                "reason", reason
        ));
        log.info("Publishing PROJECT_CLEANUP_FAILED event for project ID: {}", projectId);
        kafkaTemplate.send(A8sKafkaTopics.ORCHESTRATOR_EVENTS, String.valueOf(projectId), event);
    }
}

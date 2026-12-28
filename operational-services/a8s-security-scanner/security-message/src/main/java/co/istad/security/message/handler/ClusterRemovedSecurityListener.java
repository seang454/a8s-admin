package co.istad.security.message.handler;

import co.istad.a8scommonevents.A8sEvent;
import co.istad.a8scommonevents.A8sKafkaTopics;
import co.istad.security.service.port.input.SecurityPostureUseCase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.NoSuchElementException;

/** Without this, a removed cluster stayed in the security list for good. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ClusterRemovedSecurityListener {

    private final SecurityPostureUseCase securityPostureUseCase;

    @KafkaListener(topics = A8sKafkaTopics.CLUSTER_EVENTS, groupId = "security-scanner-cluster-group")
    public void onClusterEvent(A8sEvent<?> event) {
        if (!"CLUSTER_DELETED".equals(event.getEventType()) || event.getAggregateId() == null) return;
        String clusterId = event.getAggregateId().toString();
        try {
            securityPostureUseCase.deleteClusterSecurityRecord(clusterId, true);
            log.info("Removed the security row of deleted cluster {}", clusterId);
        } catch (NoSuchElementException ex) {
            log.debug("Deleted cluster {} had no security row", clusterId);
        }
    }
}

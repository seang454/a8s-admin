package co.istad.cluster.message;

import co.istad.a8scommonevents.A8sEvent;
import co.istad.a8scommonevents.A8sKafkaTopics;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.message.publisher.ClusterEventKafkaPublisher;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class ClusterDeletedEventTest {

    @Test
    @SuppressWarnings("unchecked")
    void theNoticeNamesTheClusterAndCarriesNoCredentials() {
        KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
        ClusterAggregate cluster = new ClusterAggregate();
        cluster.setId(UUID.randomUUID());
        cluster.setName("old");
        cluster.setAgentToken("example-token");
        cluster.setKubeconfigEncrypted("example-kubeconfig");
        new ClusterEventKafkaPublisher(kafka).publishClusterDeleted(cluster);

        ArgumentCaptor<Object> sent = ArgumentCaptor.forClass(Object.class);
        verify(kafka).send(eq(A8sKafkaTopics.CLUSTER_EVENTS), eq(cluster.getId().toString()), sent.capture());
        A8sEvent<?> event = (A8sEvent<?>) sent.getValue();
        assertThat(event.getEventType()).isEqualTo("CLUSTER_DELETED");
        assertThat(event.getAggregateId()).isEqualTo(cluster.getId());
        assertThat((Object) event.getPayload()).isEqualTo(Map.of("id", cluster.getId().toString(), "name", "old"));
    }
}

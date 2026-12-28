package co.istad.security.service;

import co.istad.a8scommonevents.A8sEvent;
import co.istad.security.message.handler.ClusterRemovedSecurityListener;
import co.istad.security.service.port.input.SecurityPostureUseCase;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ClusterRemovedListenerTest {

    private final SecurityPostureUseCase security = mock(SecurityPostureUseCase.class);
    private final ClusterRemovedSecurityListener listener = new ClusterRemovedSecurityListener(security);
    private final UUID id = UUID.randomUUID();

    @Test
    void aRemovedClusterLosesItsRow() {
        listener.onClusterEvent(new A8sEvent<>("CLUSTER_DELETED", id, Map.of("name", "old")));
        verify(security).deleteClusterSecurityRecord(id.toString(), true);
    }

    @Test
    void otherEventsChangeNothing() {
        for (String type : new String[]{"CLUSTER_CREATED", "CLUSTER_ACTIVATED", "CLUSTER_DEGRADED", "CLUSTER_ALERT_FIRED"}) {
            listener.onClusterEvent(new A8sEvent<>(type, id, Map.of()));
        }
        listener.onClusterEvent(new A8sEvent<>("CLUSTER_DELETED", null, Map.of()));
        verifyNoInteractions(security);
    }

    @Test
    void aClusterWithoutARowIsFine() {
        doThrow(new NoSuchElementException("none")).when(security).deleteClusterSecurityRecord(id.toString(), true);
        assertThatCode(() -> listener.onClusterEvent(new A8sEvent<>("CLUSTER_DELETED", id, null))).doesNotThrowAnyException();
    }
}

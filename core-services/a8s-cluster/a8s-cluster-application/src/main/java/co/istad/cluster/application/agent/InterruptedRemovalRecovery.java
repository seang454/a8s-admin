package co.istad.cluster.application.agent;

import co.istad.cluster.service.ClusterApplicationServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Lets the user retry a removal that a restart cut short. */
@Component
@RequiredArgsConstructor
public class InterruptedRemovalRecovery {

    private final ClusterApplicationServiceImpl clusterApplicationService;

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        clusterApplicationService.markInterruptedRemovals();
    }
}

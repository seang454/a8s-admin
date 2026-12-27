package co.istad.cluster.service.port.output;

import java.util.List;

/** The central cluster that collects metrics. A8S may edit one list there and read Thanos, nothing else. */
public interface CentralMonitoringPort {

    /** @return false when A8S has no login for it, so the list is still edited by hand */
    boolean isConfigured();

    /** Makes the list of customer clusters exactly this one; throws with a readable reason when it cannot. */
    void replaceTargets(List<String> addresses);
}

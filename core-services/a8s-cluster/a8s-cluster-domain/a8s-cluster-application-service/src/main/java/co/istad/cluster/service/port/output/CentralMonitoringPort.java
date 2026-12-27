package co.istad.cluster.service.port.output;

import java.util.List;
import java.util.Map;

/** The central cluster that collects metrics. A8S may edit two lists there and read Thanos, nothing else. */
public interface CentralMonitoringPort {

    /** @return false when A8S has no login for it, so the list is still edited by hand */
    boolean isConfigured();

    /** Makes the list of customer clusters exactly this one; throws with a readable reason when it cannot. */
    void replaceTargets(List<String> addresses);

    /** Makes the separate checker connect to exactly these addresses. Nothing it reads reaches a dashboard. */
    void replaceCandidates(List<String> addresses);

    /**
     * Who really answers at the addresses the checker reached: address to the cluster ID of each part of the answer,
     * "" for a part without one. Addresses that do not answer are missing.
     */
    Map<String, List<String>> seenByChecker();

    /** The same for the Thanos that everybody's dashboards use. */
    Map<String, List<String>> seenByThanos();
}

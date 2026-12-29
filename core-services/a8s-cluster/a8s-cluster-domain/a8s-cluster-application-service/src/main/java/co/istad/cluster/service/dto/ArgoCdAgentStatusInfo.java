package co.istad.cluster.service.dto;

import java.util.UUID;

/**
 * @param route      how the agent reaches Argo CD: DIRECT, BRIDGE, or null while there is no agent
 * @param bridgeMode what the owner chose: AUTO, ON or OFF
 */
public record ArgoCdAgentStatusInfo(
        UUID clusterId,
        boolean argocdInstalled,
        boolean agentDeployed,
        boolean agentReady,
        String status,
        String principalAddress,
        String agentMode,
        String message,
        String route,
        String bridgeMode
) {
    public ArgoCdAgentStatusInfo(UUID clusterId, boolean argocdInstalled, boolean agentDeployed, boolean agentReady,
                                 String status, String principalAddress, String agentMode, String message) {
        this(clusterId, argocdInstalled, agentDeployed, agentReady, status, principalAddress, agentMode, message, null, null);
    }
}

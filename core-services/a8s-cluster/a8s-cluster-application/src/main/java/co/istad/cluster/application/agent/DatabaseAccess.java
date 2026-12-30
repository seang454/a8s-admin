package co.istad.cluster.application.agent;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.port.input.GetClusterUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;

/** Who may work on the databases of a namespace. */
@Component
@RequiredArgsConstructor
public class DatabaseAccess {

    private final GetClusterUseCase clusters;
    private final WorkspaceOwnershipGuard workspaces;

    /** On their own cluster everything is theirs. On a shared one the namespace must belong to one of their workspaces. */
    public boolean mayUse(UUID clusterId, String namespace, Authentication authentication) {
        ClusterAggregate cluster = clusters.getClusterById(clusterId).orElse(null);
        if (cluster == null || authentication == null) {
            return false;
        }
        return "MANAGED".equalsIgnoreCase(cluster.getOwnershipType())
                ? workspaces.canAccessNamespace(namespace, authentication)
                : TenantSecurityUtils.canAccessOwner(cluster.getWorkspaceId(), authentication);
    }

    /**
     * Lets the backup service work on one database while its owner is away. Signed with the key of the cluster's agent, so
     * all of them end when that key is replaced.
     */
    public String permit(UUID clusterId, String namespace, String pod) {
        String key = clusters.getClusterById(clusterId).map(ClusterAggregate::getAgentToken).orElse(null);
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("The cluster has no agent key.");
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(
                    ("database-backup\n" + clusterId + "\n" + namespace + "\n" + pod).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public boolean isPermit(String permit, UUID clusterId, String namespace, String pod) {
        if (permit == null || permit.isBlank()) {
            return false;
        }
        try {
            return MessageDigest.isEqual(
                    permit.getBytes(StandardCharsets.UTF_8), permit(clusterId, namespace, pod).getBytes(StandardCharsets.UTF_8));
        } catch (IllegalStateException ex) {
            return false;
        }
    }
}

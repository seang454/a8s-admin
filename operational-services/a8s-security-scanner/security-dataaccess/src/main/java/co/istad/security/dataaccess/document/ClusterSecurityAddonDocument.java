package co.istad.security.dataaccess.document;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "cluster_security_addons")
public class ClusterSecurityAddonDocument {

    @Id
    private String clusterId;
    private String clusterName;
    private String clusterType;
    private String workspaceNamespace;
    private String status; // NOT_INSTALLED, REQUESTED, DECLINED, INSTALLING, INSTALLED_HIDDEN, ACTIVE, FAILED, UNINSTALLING
    private boolean clientVisible;
    private boolean kyvernoEnabled;
    private boolean falcoEnabled;
    private String requestedBy;
    private String requestedByUserId;
    private String requestedByEmail;
    private String requestedAt;
    private String declinedBy;
    private String declinedReason;
    private String declinedAt;
    private String dispatchedBy;
    private String dispatchedAt;
    private String installedAt;
    private String lastError;
    private java.util.List<String> dispatchLogs;
    private String updatedAt;
}

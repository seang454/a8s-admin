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
@Document(collection = "runtime_security_alerts")
public class RuntimeSecurityAlertDocument {

    @Id
    private String id;
    private String externalUuid;
    private String priority;
    private String rule;
    private String output;
    private String namespace;
    private String podName;
    private String containerName;
    private String hostname;
    private String source;
    private String status;
    private String acknowledgedBy;
    private String acknowledgedAt;
    private String occurredAt;
    private String createdAt;
}

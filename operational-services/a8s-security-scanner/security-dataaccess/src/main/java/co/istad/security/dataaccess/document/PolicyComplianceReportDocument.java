package co.istad.security.dataaccess.document;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "policy_compliance_reports")
public class PolicyComplianceReportDocument {

    @Id
    private String id;
    private String namespace;
    private String clusterName;
    private String enforcementMode;
    private int passCount;
    private int failCount;
    private int warnCount;
    private int errorCount;
    private int skipCount;
    private List<Map<String, Object>> policies;
    private String updatedAt;
}

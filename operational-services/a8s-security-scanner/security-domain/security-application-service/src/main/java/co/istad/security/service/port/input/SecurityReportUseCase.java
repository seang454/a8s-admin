package co.istad.security.service.port.input;

import java.util.Map;

/**
 * Hexagonal Input Port for real-time, white-labeled workspace Security Report operations.
 */
public interface SecurityReportUseCase {

    Map<String, Object> getOverview(String productName, String fallbackProjectName);

    Map<String, Object> searchFindings(
            String productName,
            String fallbackProjectName,
            String severity,
            String status,
            String service,
            String version,
            Boolean slaBreached,
            Boolean hasFix,
            String query,
            int page,
            int pageSize
    );

    Map<String, Object> getFindingDetail(String productName, String fallbackProjectName, long findingId);

    Map<String, Object> getDependencies(String productName, String fallbackProjectName);

    Map<String, Object> getScanHistory(String productName, String fallbackProjectName);

    Map<String, Object> listRiskAcceptances(String productName, String fallbackProjectName);

    Map<String, Object> triageFinding(
            String productName,
            String fallbackProjectName,
            long findingId,
            String action,
            String comment,
            String actor
    );

    Map<String, Object> acceptRisk(
            String productName,
            String fallbackProjectName,
            long findingId,
            String justification,
            int expirationDays,
            String actor
    );

    Map<String, Object> addNote(
            String productName,
            String fallbackProjectName,
            long findingId,
            String text,
            String actor
    );

    Map<String, Object> deleteProjectProduct(String productName, String fallbackProjectName);
}

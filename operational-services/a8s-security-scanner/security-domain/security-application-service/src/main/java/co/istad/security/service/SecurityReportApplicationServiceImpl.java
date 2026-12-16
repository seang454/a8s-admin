package co.istad.security.service;

import co.istad.security.service.port.input.SecurityReportUseCase;
import co.istad.security.service.port.output.SecurityReportEnginePort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Application service orchestrating white-labeled Security Report queries and triage commands.
 */
@Service
@RequiredArgsConstructor
public class SecurityReportApplicationServiceImpl implements SecurityReportUseCase {

    private final SecurityReportEnginePort securityReportEnginePort;

    @Override
    public Map<String, Object> getOverview(String productName, String fallbackProjectName) {
        return securityReportEnginePort.getOverview(sanitize(productName), sanitize(fallbackProjectName));
    }

    @Override
    public Map<String, Object> searchFindings(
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
    ) {
        int safePage = Math.max(1, page);
        int safePageSize = Math.min(100, Math.max(1, pageSize));
        return securityReportEnginePort.searchFindings(
                sanitize(productName),
                sanitize(fallbackProjectName),
                sanitize(severity),
                sanitize(status),
                sanitize(service),
                sanitize(version),
                slaBreached,
                hasFix,
                sanitize(query),
                safePage,
                safePageSize
        );
    }

    @Override
    public Map<String, Object> getFindingDetail(String productName, String fallbackProjectName, long findingId) {
        return securityReportEnginePort.getFindingDetail(
                sanitize(productName),
                sanitize(fallbackProjectName),
                findingId
        );
    }

    @Override
    public Map<String, Object> getDependencies(String productName, String fallbackProjectName) {
        return securityReportEnginePort.getDependencies(sanitize(productName), sanitize(fallbackProjectName));
    }

    @Override
    public Map<String, Object> getScanHistory(String productName, String fallbackProjectName) {
        return securityReportEnginePort.getScanHistory(sanitize(productName), sanitize(fallbackProjectName));
    }

    @Override
    public Map<String, Object> listRiskAcceptances(String productName, String fallbackProjectName) {
        return securityReportEnginePort.listRiskAcceptances(sanitize(productName), sanitize(fallbackProjectName));
    }

    @Override
    public Map<String, Object> triageFinding(
            String productName,
            String fallbackProjectName,
            long findingId,
            String action,
            String comment,
            String actor
    ) {
        return securityReportEnginePort.triageFinding(
                sanitize(productName),
                sanitize(fallbackProjectName),
                findingId,
                sanitize(action),
                sanitize(comment),
                sanitize(actor)
        );
    }

    @Override
    public Map<String, Object> acceptRisk(
            String productName,
            String fallbackProjectName,
            long findingId,
            String justification,
            int expirationDays,
            String actor
    ) {
        int safeDays = Math.min(365, Math.max(1, expirationDays));
        return securityReportEnginePort.acceptRisk(
                sanitize(productName),
                sanitize(fallbackProjectName),
                findingId,
                sanitize(justification),
                safeDays,
                sanitize(actor)
        );
    }

    @Override
    public Map<String, Object> addNote(
            String productName,
            String fallbackProjectName,
            long findingId,
            String text,
            String actor
    ) {
        return securityReportEnginePort.addNote(
                sanitize(productName),
                sanitize(fallbackProjectName),
                findingId,
                sanitize(text),
                sanitize(actor)
        );
    }

    @Override
    public Map<String, Object> deleteProjectProduct(String productName, String fallbackProjectName) {
        return securityReportEnginePort.deleteProjectProduct(sanitize(productName), sanitize(fallbackProjectName));
    }

    private String sanitize(String value) {
        return value == null ? "" : value.trim();
    }
}

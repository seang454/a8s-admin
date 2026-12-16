package co.istad.security.dataaccess.mapper;

import co.istad.security.dataaccess.document.SecurityScanJobDocument;
import co.istad.security.domain.aggregate.SecurityScanJobAggregate;
import co.istad.security.domain.enums.ScanStatus;
import co.istad.security.domain.enums.ScannerType;
import javax.annotation.processing.Generated;
import org.springframework.stereotype.Component;

@Generated(
    value = "org.mapstruct.ap.MappingProcessor",
    date = "2026-12-14T21:34:01+0700",
    comments = "version: 1.5.5.Final, compiler: javac, environment: Java 21.0.6 (Oracle Corporation)"
)
@Component
public class SecurityScanJobDataAccessMapperImpl implements SecurityScanJobDataAccessMapper {

    @Override
    public SecurityScanJobDocument toDocument(SecurityScanJobAggregate aggregate) {
        if ( aggregate == null ) {
            return null;
        }

        SecurityScanJobDocument.SecurityScanJobDocumentBuilder securityScanJobDocument = SecurityScanJobDocument.builder();

        securityScanJobDocument.id( aggregate.getId() );
        securityScanJobDocument.projectId( aggregate.getProjectId() );
        securityScanJobDocument.containerImage( aggregate.getContainerImage() );
        if ( aggregate.getScannerType() != null ) {
            securityScanJobDocument.scannerType( aggregate.getScannerType().name() );
        }
        if ( aggregate.getStatus() != null ) {
            securityScanJobDocument.status( aggregate.getStatus().name() );
        }
        securityScanJobDocument.criticalVulnerabilities( aggregate.getCriticalVulnerabilities() );
        securityScanJobDocument.highVulnerabilities( aggregate.getHighVulnerabilities() );
        securityScanJobDocument.mediumVulnerabilities( aggregate.getMediumVulnerabilities() );
        securityScanJobDocument.lowVulnerabilities( aggregate.getLowVulnerabilities() );
        securityScanJobDocument.startedAt( aggregate.getStartedAt() );
        securityScanJobDocument.finishedAt( aggregate.getFinishedAt() );

        return securityScanJobDocument.build();
    }

    @Override
    public SecurityScanJobAggregate toDomain(SecurityScanJobDocument doc) {
        if ( doc == null ) {
            return null;
        }

        SecurityScanJobAggregate.SecurityScanJobAggregateBuilder<?, ?> securityScanJobAggregate = SecurityScanJobAggregate.builder();

        securityScanJobAggregate.id( doc.getId() );
        securityScanJobAggregate.projectId( doc.getProjectId() );
        securityScanJobAggregate.containerImage( doc.getContainerImage() );
        if ( doc.getScannerType() != null ) {
            securityScanJobAggregate.scannerType( Enum.valueOf( ScannerType.class, doc.getScannerType() ) );
        }
        if ( doc.getStatus() != null ) {
            securityScanJobAggregate.status( Enum.valueOf( ScanStatus.class, doc.getStatus() ) );
        }
        securityScanJobAggregate.criticalVulnerabilities( doc.getCriticalVulnerabilities() );
        securityScanJobAggregate.highVulnerabilities( doc.getHighVulnerabilities() );
        securityScanJobAggregate.mediumVulnerabilities( doc.getMediumVulnerabilities() );
        securityScanJobAggregate.lowVulnerabilities( doc.getLowVulnerabilities() );
        securityScanJobAggregate.startedAt( doc.getStartedAt() );
        securityScanJobAggregate.finishedAt( doc.getFinishedAt() );

        return securityScanJobAggregate.build();
    }
}

package co.istad.security.dataaccess.repository;

import co.istad.security.dataaccess.document.PolicyComplianceReportDocument;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface PolicyComplianceReportMongoRepository extends MongoRepository<PolicyComplianceReportDocument, String> {
}

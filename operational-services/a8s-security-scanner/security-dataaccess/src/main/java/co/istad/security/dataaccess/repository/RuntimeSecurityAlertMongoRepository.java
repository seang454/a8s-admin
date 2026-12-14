package co.istad.security.dataaccess.repository;

import co.istad.security.dataaccess.document.RuntimeSecurityAlertDocument;
import org.springframework.data.mongodb.repository.MongoRepository;

public interface RuntimeSecurityAlertMongoRepository extends MongoRepository<RuntimeSecurityAlertDocument, String> {
}

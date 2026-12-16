package co.istad.security.dataaccess.repository;

import co.istad.security.dataaccess.document.ClusterSecurityAddonDocument;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;
import java.util.Optional;

public interface ClusterSecurityAddonMongoRepository extends MongoRepository<ClusterSecurityAddonDocument, String> {
    Optional<ClusterSecurityAddonDocument> findFirstByWorkspaceNamespaceIgnoreCase(String workspaceNamespace);
    List<ClusterSecurityAddonDocument> findAllByWorkspaceNamespaceIgnoreCase(String workspaceNamespace);
}

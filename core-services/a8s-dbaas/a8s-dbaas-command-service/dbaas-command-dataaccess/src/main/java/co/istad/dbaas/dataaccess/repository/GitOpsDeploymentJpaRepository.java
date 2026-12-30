package co.istad.dbaas.dataaccess.repository;

import co.istad.dbaas.dataaccess.entity.GitOpsDeploymentJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface GitOpsDeploymentJpaRepository extends JpaRepository<GitOpsDeploymentJpaEntity, String> {
    Optional<GitOpsDeploymentJpaEntity> findFirstByDeploymentId(String deploymentId);

    List<GitOpsDeploymentJpaEntity> findAllByKindAndNamespaceOrderByCreatedAtDesc(String kind, String namespace);

    List<GitOpsDeploymentJpaEntity> findAllByTargetClusterName(String targetClusterName);
}

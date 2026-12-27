package co.istad.cluster.dataaccess.repository;

import co.istad.cluster.dataaccess.entity.TrustedOwnerJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface TrustedOwnerJpaRepository extends JpaRepository<TrustedOwnerJpaEntity, UUID> {
}

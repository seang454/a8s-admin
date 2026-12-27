package co.istad.cluster.dataaccess.adapter;

import co.istad.cluster.dataaccess.entity.TrustedOwnerJpaEntity;
import co.istad.cluster.dataaccess.repository.TrustedOwnerJpaRepository;
import co.istad.cluster.service.port.output.TrustedOwnersPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
public class TrustedOwnersAdapter implements TrustedOwnersPort {

    private final TrustedOwnerJpaRepository repository;

    @Override
    public Set<UUID> findAll() {
        return repository.findAll().stream().map(TrustedOwnerJpaEntity::getOwnerId).collect(Collectors.toSet());
    }

    @Override
    public void trust(UUID ownerId) {
        if (!repository.existsById(ownerId)) repository.save(new TrustedOwnerJpaEntity(ownerId, Instant.now()));
    }

    @Override
    public void distrust(UUID ownerId) {
        repository.deleteById(ownerId);
    }
}

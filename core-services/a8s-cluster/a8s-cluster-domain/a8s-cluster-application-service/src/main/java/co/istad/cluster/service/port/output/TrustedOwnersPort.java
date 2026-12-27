package co.istad.cluster.service.port.output;

import java.util.Set;
import java.util.UUID;

/** Owners whose gRPC clusters an admin approves in advance. */
public interface TrustedOwnersPort {

    Set<UUID> findAll();

    void trust(UUID ownerId);

    void distrust(UUID ownerId);
}

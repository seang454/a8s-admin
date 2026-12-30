package co.istad.dbaas.dataaccess.entity;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class DatabaseDeploymentJpaEntityTest {

    @Test
    void aNewDeploymentAlwaysHasACreationTime() {
        DatabaseDeploymentJpaEntity withoutTime = new DatabaseDeploymentJpaEntity();
        withoutTime.setCreatedAt();
        assertNotNull(withoutTime.getCreatedAt());

        Instant known = Instant.parse("2026-01-01T00:00:00Z");
        DatabaseDeploymentJpaEntity withTime = DatabaseDeploymentJpaEntity.builder().createdAt(known).build();
        withTime.setCreatedAt();
        assertEquals(known, withTime.getCreatedAt());
    }
}

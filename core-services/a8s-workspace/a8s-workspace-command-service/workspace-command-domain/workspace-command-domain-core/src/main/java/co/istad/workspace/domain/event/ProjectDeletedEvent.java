package co.istad.workspace.domain.event;

import lombok.Builder;

import java.time.Instant;
import java.util.UUID;

@Builder
public record ProjectDeletedEvent(
        UUID projectId,
        Instant deletedAt
) {}

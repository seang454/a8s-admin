package co.istad.dbaas.query.service;

import co.istad.dbaas.domain.aggregate.DatabaseSummaryProjection;
import co.istad.dbaas.query.service.port.input.GetDatabaseSummaryUseCase;
import co.istad.dbaas.query.service.port.output.DatabaseSummaryRepositoryPort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class DatabaseQueryServiceImpl implements GetDatabaseSummaryUseCase {

    private final DatabaseSummaryRepositoryPort repositoryPort;

    @Override
    public Optional<DatabaseSummaryProjection> getSummaryById(UUID id) {
        return repositoryPort.findById(id);
    }

    @Override
    public List<DatabaseSummaryProjection> getSummariesByWorkspaceId(UUID workspaceId) {
        return repositoryPort.findAllByWorkspaceId(workspaceId)
                .stream()
                .filter(database -> !"TERMINATED".equals(database.getStatus()))
                .toList();
    }
}

package co.istad.dbaas.service;

import co.istad.dbaas.domain.aggregate.DatabaseDeploymentAggregate;
import co.istad.dbaas.domain.enums.DatabaseStatus;
import co.istad.dbaas.service.port.input.DeployDatabaseUseCase;
import co.istad.dbaas.service.port.input.GetDatabaseDeploymentUseCase;
import co.istad.dbaas.service.port.output.DatabaseDeploymentRepositoryPort;
import co.istad.dbaas.service.port.output.DatabaseEventPublisherPort;
import co.istad.dbaas.service.port.output.DatabaseK8sProvisioningPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.axonframework.commandhandling.gateway.CommandGateway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class DatabaseDeploymentApplicationServiceImpl implements DeployDatabaseUseCase, GetDatabaseDeploymentUseCase {

    private final DatabaseDeploymentRepositoryPort repositoryPort;
    private final DatabaseEventPublisherPort eventPublisherPort;
    private final CommandGateway commandGateway;

    @Autowired(required = false)
    private DatabaseK8sProvisioningPort k8sProvisioningPort;

    @Override
    public DatabaseDeploymentAggregate deployDatabase(DeployDatabaseCommand command) {
        log.info("Dispatching DeployDatabaseCommand via Axon CommandGateway for database: {}", command.name());
        UUID databaseId = UUID.randomUUID();

        co.istad.dbaas.domain.command.DeployDatabaseCommand axonCommand =
                new co.istad.dbaas.domain.command.DeployDatabaseCommand(
                        databaseId,
                        command.workspaceId(),
                        command.name(),
                        command.engine(),
                        command.version(),
                        command.topology(),
                        command.profile(),
                        command.storageSize()
                );

        commandGateway.sendAndWait(axonCommand);

        DatabaseDeploymentAggregate aggregate = repositoryPort.findById(databaseId).orElseGet(() -> repositoryPort.save(
                DatabaseDeploymentAggregate.builder()
                        .id(databaseId)
                        .workspaceId(command.workspaceId())
                        .name(command.name())
                        .engine(command.engine())
                        .engineVersion(command.version())
                        .topology(command.topology())
                        .profile(command.profile())
                        .storageSize(command.storageSize())
                        .status(DatabaseStatus.PROVISIONING)
                        .build()
        ));

        // Provision to Kubernetes via Fabric8 only when NOT delegated to multi-cluster GitOps (argocd-agent)
        if (k8sProvisioningPort != null && !command.skipDirectK8sProvisioning()) {
            try {
                k8sProvisioningPort.provisionDatabaseInstance(aggregate, null);
                log.info("Kubernetes DBaaS provisioning triggered for database '{}'", aggregate.getName());
            } catch (Exception ex) {
                log.error("Saga compensating rollback: Kubernetes provisioning failed for database '{}' ({}), terminating record.",
                        aggregate.getName(), databaseId, ex);
                // Dispatch through Axon so the compensation event is ordered AFTER DatabaseDeployedEvent.
                // A direct deleteById() can race the async 'dbaas-group' projection (which would re-insert the row)
                // and would never reach dbaas-query-service.
                try {
                    commandGateway.sendAndWait(new co.istad.dbaas.domain.command.TerminateDatabaseCommand(databaseId));
                } catch (Exception compensateEx) {
                    log.error("Saga TerminateDatabaseCommand failed for database {}: {}", databaseId, compensateEx.getMessage());
                    repositoryPort.deleteById(databaseId);
                }
                throw new IllegalStateException("Database provisioning failed and was rolled back: " + ex.getMessage(), ex);
            }
        } else if (command.skipDirectK8sProvisioning()) {
            log.info("Skipping direct Fabric8 K8s provisioning for database '{}' (delegated to GitOps / argocd-agent)", aggregate.getName());
        }

        return aggregate;
    }

    @Override
    public void deleteDatabase(UUID id) {
        log.info("Deleting database deployment ID: {}", id);
        try {
            commandGateway.sendAndWait(new co.istad.dbaas.domain.command.TerminateDatabaseCommand(id));
        } catch (Exception ex) {
            log.warn("TerminateDatabaseCommand dispatch warning for {}: {}", id, ex.getMessage());
        }
        repositoryPort.deleteById(id);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<DatabaseDeploymentAggregate> getDatabaseById(UUID id) {
        return repositoryPort.findById(id);
    }

    @Override
    @Transactional(readOnly = true)
    public List<DatabaseDeploymentAggregate> getDatabasesByWorkspaceId(UUID workspaceId) {
        return repositoryPort.findAllByWorkspaceId(workspaceId);
    }
}

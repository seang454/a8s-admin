package co.istad.dbaas.dataaccess.adapter;

import co.istad.dbaas.dataaccess.entity.GitOpsDeploymentJpaEntity;
import co.istad.dbaas.dataaccess.repository.GitOpsDeploymentJpaRepository;
import co.istad.dbaas.service.port.output.GitOpsDeploymentRegistryPort;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
@RequiredArgsConstructor
public class GitOpsDeploymentRegistryAdapter implements GitOpsDeploymentRegistryPort {

    private static final TypeReference<LinkedHashMap<String, Object>> DETAILS = new TypeReference<>() {};

    private final GitOpsDeploymentJpaRepository repository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public void save(Entry entry) {
        repository.save(GitOpsDeploymentJpaEntity.builder()
                .id(idOf(entry))
                .kind(entry.kind().name())
                .deploymentId(entry.deploymentId())
                .targetClusterName(entry.targetClusterName())
                .namespace(entry.namespace())
                .releaseName(entry.releaseName())
                .detailsJson(write(entry.details()))
                .createdAt(Instant.now())
                .build());
    }

    @Override
    public Optional<Entry> findByDeploymentId(String deploymentId) {
        return repository.findFirstByDeploymentId(deploymentId).map(this::toEntry);
    }

    @Override
    public List<Entry> findAll(Kind kind, String namespace) {
        return repository.findAllByKindAndNamespaceOrderByCreatedAtDesc(kind.name(), namespace)
                .stream()
                .map(this::toEntry)
                .toList();
    }

    @Override
    public List<Entry> findAllOnCluster(String targetClusterName) {
        return repository.findAllByTargetClusterName(targetClusterName).stream().map(this::toEntry).toList();
    }

    @Override
    public void delete(Entry entry) {
        repository.deleteById(idOf(entry));
    }

    private static String idOf(Entry entry) {
        return String.join("/", entry.kind().name(), entry.targetClusterName(), entry.namespace(), entry.releaseName());
    }

    private Entry toEntry(GitOpsDeploymentJpaEntity entity) {
        return new Entry(Kind.valueOf(entity.getKind()), entity.getDeploymentId(), entity.getTargetClusterName(),
                entity.getNamespace(), entity.getReleaseName(), read(entity.getDetailsJson()));
    }

    private String write(Map<String, Object> details) {
        try {
            return objectMapper.writeValueAsString(details);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not store the database details: " + ex.getMessage(), ex);
        }
    }

    private Map<String, Object> read(String json) {
        try {
            return objectMapper.readValue(json, DETAILS);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not read the stored database details: " + ex.getMessage(), ex);
        }
    }
}

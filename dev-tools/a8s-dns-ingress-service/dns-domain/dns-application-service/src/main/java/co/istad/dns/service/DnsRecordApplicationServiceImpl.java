package co.istad.dns.service;

import co.istad.dns.domain.aggregate.DnsRecordAggregate;
import co.istad.dns.domain.enums.DnsRecordType;
import co.istad.dns.service.port.input.CreateDnsRecordUseCase;
import co.istad.dns.service.port.input.GetDnsRecordUseCase;
import co.istad.dns.service.port.output.DnsProviderPort;
import co.istad.dns.service.port.output.DnsRecordRepositoryPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
public class DnsRecordApplicationServiceImpl implements CreateDnsRecordUseCase, GetDnsRecordUseCase {

    private final DnsRecordRepositoryPort repositoryPort;

    @Autowired(required = false)
    private DnsProviderPort dnsProviderPort;

    @Override
    public DnsRecordAggregate createDnsRecord(CreateDnsRecordCommand command) {
        if (dnsProviderPort != null) {
            String recordType = command.type() != null ? command.type().name() : DnsRecordType.A.name();
            dnsProviderPort.createRecord(
                    command.hostname(),
                    recordType,
                    command.targetValue(),
                    command.ttl(),
                    command.proxied()
            );
        }

        Optional<DnsRecordAggregate> existing = repositoryPort.findByHostname(command.hostname());
        if (existing.isPresent()) {
            DnsRecordAggregate rec = existing.get();
            rec.setTargetValue(command.targetValue());
            rec.setTtl(command.ttl() > 0 ? command.ttl() : 300);
            rec.setProxied(command.proxied());
            rec.setClusterId(command.clusterId());
            return repositoryPort.save(rec);
        }

        DnsRecordAggregate record = DnsRecordAggregate.createNew(
                command.workspaceId(),
                command.clusterId(),
                command.hostname(),
                command.type(),
                command.targetValue(),
                command.ttl(),
                command.proxied()
        );
        return repositoryPort.save(record);
    }

    public int deleteRecordsByClusterId(UUID clusterId) {
        List<DnsRecordAggregate> records = repositoryPort.findAllByClusterId(clusterId);
        for (DnsRecordAggregate record : records) {
            if (dnsProviderPort != null) {
                String type = record.getRecordType() != null ? record.getRecordType().name() : DnsRecordType.A.name();
                dnsProviderPort.deleteByHostname(record.getHostname(), type);
            }
            repositoryPort.deleteById(record.getId());
        }
        log.info("Cleaned up {} DNS record(s) for cluster {}", records.size(), clusterId);
        return records.size();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<DnsRecordAggregate> getDnsRecordById(UUID id) {
        return repositoryPort.findById(id);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<DnsRecordAggregate> getDnsRecordByHostname(String hostname) {
        return repositoryPort.findByHostname(hostname);
    }

    @Override
    @Transactional(readOnly = true)
    public List<DnsRecordAggregate> getDnsRecordsByWorkspaceId(UUID workspaceId) {
        return repositoryPort.findAllByWorkspaceId(workspaceId);
    }
}

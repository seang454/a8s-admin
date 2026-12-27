package co.istad.cluster.service.port.output;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.dto.ClusterMetricsStatus;

public interface ClusterMetricsStatusPort {
    ClusterMetricsStatus check(ClusterAggregate cluster);
}

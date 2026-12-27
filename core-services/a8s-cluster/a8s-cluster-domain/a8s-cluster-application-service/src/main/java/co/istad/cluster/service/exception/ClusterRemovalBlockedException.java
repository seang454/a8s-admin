package co.istad.cluster.service.exception;

import co.istad.cluster.service.dto.ClusterRemovalPlan;
import lombok.Getter;

/** The cluster was left untouched because removing it now would be unsafe. */
@Getter
public class ClusterRemovalBlockedException extends RuntimeException {
    private final transient ClusterRemovalPlan plan;

    public ClusterRemovalBlockedException(ClusterRemovalPlan plan) {
        super(plan.message());
        this.plan = plan;
    }
}

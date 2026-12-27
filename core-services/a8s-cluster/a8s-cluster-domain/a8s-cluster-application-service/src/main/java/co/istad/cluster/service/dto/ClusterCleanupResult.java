package co.istad.cluster.service.dto;

import java.util.List;

/**
 * @param leftovers things that should be gone but are not, or could not be checked
 * @param kept      things left in place on purpose
 */
public record ClusterCleanupResult(List<String> leftovers, List<String> kept) {
    public boolean complete() {
        return leftovers.isEmpty();
    }
}

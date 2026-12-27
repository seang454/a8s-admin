package co.istad.cluster.service.dto;

import java.util.List;

/**
 * What removing a cluster would do, worked out from the cluster itself before anything is deleted.
 *
 * @param canRemove         false while projects or databases still run there, or the cluster cannot be checked
 * @param reachable         false when A8S has no connection to the cluster
 * @param message           why it cannot be removed, or null
 * @param stillRunning      projects, databases and stored data that must be deleted first
 * @param toRemove          tools A8S installed
 * @param needsConfirmation tools A8S cannot prove it installed; removed only when the user confirms each one
 * @param toKeep            tools that stay, with the reason
 * @param warnings          other things that stop working
 */
public record ClusterRemovalPlan(
        boolean canRemove,
        boolean reachable,
        String message,
        List<RunningItem> stillRunning,
        List<ToolItem> toRemove,
        List<ToolItem> needsConfirmation,
        List<ToolItem> toKeep,
        List<String> warnings
) {
    public record RunningItem(String kind, String name, String namespace) {}

    public record ToolItem(String key, String name, String reason) {}

    public static ClusterRemovalPlan unreachable(String message) {
        return new ClusterRemovalPlan(false, false, message, List.of(), List.of(), List.of(), List.of(), List.of());
    }

    /** Nothing was ever installed, so only the A8S entry goes. */
    public static ClusterRemovalPlan nothingInstalled() {
        return new ClusterRemovalPlan(true, false, null, List.of(), List.of(), List.of(), List.of(), List.of());
    }
}

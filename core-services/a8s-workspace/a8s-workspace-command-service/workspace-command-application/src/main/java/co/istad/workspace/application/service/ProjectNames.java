package co.istad.workspace.application.service;

import co.istad.workspace.domain.aggregate.ProjectAggregate;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * A project is deployed, reached and removed by its name. Two projects of one workspace with the same name
 * are therefore the same app in the cluster: the second replaces the first, and deleting one removes both.
 */
public final class ProjectNames {

    public static final String TAKEN =
            "This project name is already used in your workspace. Choose another name for this project.";

    /** The pipelines shorten names to this. */
    private static final int MAX_LENGTH = 40;

    private ProjectNames() {}

    /** The projects that end up under the same name as this one. */
    public static List<ProjectAggregate> sharing(List<ProjectAggregate> workspaceProjects, String name, UUID exceptId) {
        String wanted = deployedName(name);
        return workspaceProjects.stream()
                .filter(project -> !project.getId().equals(exceptId))
                .filter(project -> deployedName(project.getName()).equals(wanted))
                .toList();
    }

    /** What the pipelines (slugify in update-gitops.sh) make of a name. */
    static String deployedName(String name) {
        String slug = (name == null ? "" : name).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9-]+", "-")
                .replaceAll("-{2,}", "-")
                .replaceAll("^-|-$", "");
        return (slug.length() > MAX_LENGTH ? slug.substring(0, MAX_LENGTH) : slug).replaceAll("-$", "");
    }
}

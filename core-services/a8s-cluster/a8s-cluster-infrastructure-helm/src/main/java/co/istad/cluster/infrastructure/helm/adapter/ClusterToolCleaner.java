package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.domain.aggregate.ClusterAggregate;
import co.istad.cluster.service.dto.ClusterCleanupResult;
import co.istad.cluster.service.dto.ClusterRemovalPlan;
import co.istad.cluster.service.dto.ClusterRemovalPlan.RunningItem;
import co.istad.cluster.service.dto.ClusterRemovalPlan.ToolItem;
import co.istad.cluster.service.exception.ClusterRemovalBlockedException;
import io.fabric8.kubernetes.api.model.APIResource;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ManagedFieldsEntry;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolume;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.rbac.ClusterRole;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Removes what A8S installed on a cluster, and only that.
 *
 * <p>Three rules hold everywhere: nothing starts while a project or database is still there; a tool goes only
 * if A8S installed it (or the user confirmed it); and a tool something else still needs is kept.</p>
 */
@Slf4j
class ClusterToolCleaner {

    static final String A8S_NAMESPACE = "a8s-system";
    /** Written on the cluster before the first install, so a later removal knows what was already there. */
    static final String INSTALL_RECORD = "a8s-installed-tools";
    private static final String BY_A8S = "a8s";
    private static final String ALREADY_THERE = "existing";
    private static final String DEFAULT_STORAGE_CLASS = "storageclass.kubernetes.io/is-default-class";
    private static final Pattern WORKSPACE_NAMESPACE = Pattern.compile("ws-[a-z0-9-]+-[0-9a-f]{6}");

    /** Controllers and manual tweaks. Anything else that wrote to an object may be the one that installed it. */
    private static final List<String> NOT_INSTALLERS = List.of(
            "kube-controller-manager", "kube-apiserver", "kube-scheduler", "kubelet", "manager",
            "kubectl-edit", "kubectl-patch", "kubectl-rollout", "kubectl-scale", "kubectl-set",
            "kubectl-label", "kubectl-annotate", "fabric8", "okhttp", "Java-http-client", "a8s");

    enum Owner { A8S, SOMEONE_ELSE, UNKNOWN }

    /** @param crds API group to the resource plurals A8S installs in it; an empty set means the whole group */
    private record Tool(String key, String name, String namespace, boolean ownNamespace, boolean viaHelm,
                        List<String> deployments, List<String> roles, Map<String, Set<String>> crds) {}

    private static final Set<String> ALL = Set.of();

    private static final List<Tool> TOOLS = List.of(
            new Tool("argocd", "Argo CD", "argocd", true, false,
                    List.of("argocd-server", "argocd-repo-server"),
                    List.of("argocd-application-controller", "argocd-applicationset-controller", "argocd-server"),
                    Map.of("argoproj.io", Set.of("applications", "applicationsets", "appprojects"))),
            new Tool("kyverno", "Kyverno", "kyverno", true, true, List.of(), List.of(),
                    Map.of("kyverno.io", ALL, "policies.kyverno.io", ALL, "reports.kyverno.io", ALL, "wgpolicyk8s.io", ALL)),
            new Tool("falco", "Falco", "falco", true, true, List.of(), List.of(), Map.of()),
            new Tool("postgres-operator", "PostgreSQL operator", "cnpg-system", true, false,
                    List.of("cnpg-controller-manager"), List.of("cnpg-manager"),
                    Map.of("postgresql.cnpg.io", ALL)),
            new Tool("redis-operator", "Redis operator", "databases", false, false,
                    List.of("redis-operator"), List.of("redis-operator"),
                    Map.of("redis.redis.opstreelabs.in", ALL)),
            new Tool("mongodb-operator", "MongoDB operator", "databases", false, false,
                    List.of("percona-server-mongodb-operator"), List.of("percona-server-mongodb-operator"),
                    Map.of("psmdb.percona.com", ALL)),
            new Tool("mysql-operator", "MySQL operator", "databases", false, false,
                    List.of("percona-xtradb-cluster-operator"), List.of("percona-xtradb-cluster-operator"),
                    Map.of("pxc.percona.com", ALL)),
            new Tool("cassandra-operator", "Cassandra operator", "databases", false, false,
                    List.of("k8ssandra-operator", "cass-operator"), List.of("k8ssandra-operator", "cass-operator"),
                    Map.of("k8ssandra.io", ALL, "config.k8ssandra.io", ALL, "replication.k8ssandra.io", ALL,
                            "medusa.k8ssandra.io", ALL, "reaper.k8ssandra.io", ALL, "stargate.k8ssandra.io", ALL,
                            "control.k8ssandra.io", ALL, "cassandra.datastax.com", ALL)),
            new Tool("cert-manager", "cert-manager", "cert-manager", true, false,
                    List.of("cert-manager"), List.of("cert-manager"),
                    Map.of("cert-manager.io", ALL, "acme.cert-manager.io", ALL)),
            new Tool("metrics-server", "Metrics Server", "kube-system", false, false,
                    List.of("metrics-server"), List.of("system:metrics-server", "system:aggregated-metrics-reader"),
                    Map.of()),
            new Tool("longhorn", "Longhorn storage", "longhorn-system", true, true, List.of(), List.of(),
                    Map.of("longhorn.io", ALL)),
            new Tool("local-path", "Local storage", "local-path-storage", true, false,
                    List.of("local-path-provisioner"), List.of("local-path-provisioner-role"), Map.of()));

    /** Traefik and the monitoring agents live beside the A8S agent and are always A8S's own. */
    private static final Tool CORE = new Tool("a8s", "A8S agent, Traefik and monitoring", A8S_NAMESPACE, true, false,
            List.of(), List.of("traefik-ingress-controller", "kube-state-metrics", "a8s-prometheus", "a8s-alloy-shipper",
            "argocd-agent-agent"), Map.of("traefik.io", ALL));

    private static final Map<String, String> DATABASES = Map.of(
            "postgres-operator", "PostgreSQL", "redis-operator", "Redis", "mongodb-operator", "MongoDB",
            "mysql-operator", "MySQL", "cassandra-operator", "Cassandra");

    private static final Set<String> SHARED_NAMESPACES = Set.of("databases", "monitoring");

    /** Created by the tools themselves while they work; they say nothing about who uses the tool. */
    private static final Set<String> BY_PRODUCTS = Set.of("certificaterequests", "orders", "challenges",
            "updaterequests", "appprojects", "policyreports", "clusterpolicyreports", "ephemeralreports",
            "clusterephemeralreports", "admissionreports", "backgroundscanreports", "clusteradmissionreports",
            "clusterbackgroundscanreports");

    @FunctionalInterface
    interface HelmUninstaller {
        void uninstall(String release, String namespace, String timeout) throws Exception;
    }

    private final Duration timeout;
    private final Duration poll;

    ClusterToolCleaner(Duration timeout, Duration poll) {
        this.timeout = timeout;
        this.poll = poll;
    }

    // ------------------------------------------------------------------
    // Remembering what was there before
    // ------------------------------------------------------------------

    /**
     * Call before installing anything. Tools that are missing now are about to be installed by A8S; on a
     * cluster A8S never touched, tools that are present belong to the user. Existing entries never change.
     */
    void recordBeforeInstall(KubernetesClient client) {
        Map<String, String> known = readRecord(client);
        boolean firstTime = known.isEmpty()
                && client.configMaps().inNamespace(A8S_NAMESPACE).withName("a8s-cluster-identity").get() == null;
        Map<String, String> found = new LinkedHashMap<>();
        Map<String, String> owned = OwnerTools.find(client);
        for (Tool tool : TOOLS) {
            if (tool.viaHelm() && !"longhorn".equals(tool.key())) continue; // recorded when the add-on is installed
            note(found, "tool." + tool.key(), isInstalled(client, tool), firstTime);
            // The owner may run it under another name; Longhorn looks the same whoever installed it.
            if (owned.containsKey(tool.key()) && !"longhorn".equals(tool.key())) {
                found.put("tool." + tool.key(), ALREADY_THERE);
            }
        }
        for (Tool tool : withCore()) {
            for (String group : tool.crds().keySet()) {
                note(found, "crds." + group, client.getApiGroup(group) != null, firstTime);
            }
        }
        for (String namespace : SHARED_NAMESPACES) {
            note(found, "namespace." + namespace, client.namespaces().withName(namespace).get() != null, firstTime);
        }
        if (firstTime) {
            client.storage().v1().storageClasses().list().getItems().stream()
                    .filter(ClusterToolCleaner::isDefault)
                    .findFirst()
                    .ifPresent(sc -> found.put("default-storage-class", sc.getMetadata().getName()));
        }
        found.keySet().removeAll(known.keySet());
        writeRecord(client, known, found);
    }

    /** Same, for one add-on that is installed on request. */
    void recordBeforeAddon(KubernetesClient client, String key) {
        Map<String, String> known = readRecord(client);
        Tool tool = TOOLS.stream().filter(t -> t.key().equals(key)).findFirst().orElseThrow();
        if (!known.containsKey("tool." + key) && !isInstalled(client, tool)) {
            writeRecord(client, known, Map.of("tool." + key, BY_A8S));
        }
    }

    /** True only when the record says so; without a record nobody knows. */
    boolean isRecordedAsOurs(KubernetesClient client, String key) {
        return BY_A8S.equals(readRecord(client).get("tool." + key));
    }

    private static void note(Map<String, String> found, String key, boolean present, boolean firstTime) {
        if (!present) {
            found.put(key, BY_A8S);
        } else if (firstTime) {
            found.put(key, ALREADY_THERE);
        }
    }

    private Map<String, String> readRecord(KubernetesClient client) {
        ConfigMap record = client.configMaps().inNamespace(A8S_NAMESPACE).withName(INSTALL_RECORD).get();
        return record != null && record.getData() != null ? record.getData() : Map.of();
    }

    private void writeRecord(KubernetesClient client, Map<String, String> known, Map<String, String> added) {
        if (added.isEmpty()) return;
        if (client.namespaces().withName(A8S_NAMESPACE).get() == null) {
            client.namespaces().resource(new NamespaceBuilder().withNewMetadata().withName(A8S_NAMESPACE)
                    .addToLabels("app.kubernetes.io/part-of", "a8s-platform").endMetadata().build()).create();
        }
        Map<String, String> data = new LinkedHashMap<>(known);
        data.putAll(added);
        client.configMaps().inNamespace(A8S_NAMESPACE).resource(new ConfigMapBuilder()
                .withNewMetadata().withName(INSTALL_RECORD).withNamespace(A8S_NAMESPACE)
                .addToLabels("app.kubernetes.io/part-of", "a8s-platform").endMetadata()
                .withData(data).build()).forceConflicts().serverSideApply();
    }

    // ------------------------------------------------------------------
    // Planning (read only)
    // ------------------------------------------------------------------

    ClusterRemovalPlan plan(KubernetesClient client, ClusterAggregate cluster) {
        ConfigMap identity = client.configMaps().inNamespace(A8S_NAMESPACE).withName("a8s-cluster-identity").get();
        String installedFor = identity != null && identity.getData() != null ? identity.getData().get("CLUSTER_ID") : null;
        if (installedFor != null && cluster.getId() != null && !installedFor.equals(cluster.getId().toString())) {
            return new ClusterRemovalPlan(false, true,
                    "This Kubernetes cluster now belongs to another cluster entry in A8S, so its tools must stay.",
                    List.of(), List.of(), List.of(), List.of(), List.of());
        }

        Map<String, String> record = readRecord(client);
        List<String> namespaces = client.namespaces().list().getItems().stream()
                .map(ns -> ns.getMetadata().getName()).toList();
        List<PersistentVolume> volumes = client.persistentVolumes().list().getItems();

        List<RunningItem> running = new ArrayList<>();
        for (String namespace : namespaces) {
            if (isWorkspace(namespace)) running.addAll(contentsOf(client, namespace));
        }

        List<ToolItem> remove = new ArrayList<>();
        List<ToolItem> confirm = new ArrayList<>();
        List<ToolItem> keep = new ArrayList<>();
        for (Tool tool : TOOLS) {
            // After an unfinished removal only resource types may be left; a retry must still find them.
            boolean installed = isInstalled(client, tool)
                    || (BY_A8S.equals(record.get("tool." + tool.key())) && hasRemovableTypes(client, record, tool));
            Owner owner = installed ? ownerOf(client, record, tool) : null;
            List<String> usedBy = new ArrayList<>();
            for (GenericKubernetesResource item : customResources(client, tool)) {
                String namespace = item.getMetadata().getNamespace();
                String where = "Application".equals(item.getKind()) ? destinationOf(item) : namespace;
                String name = item.getMetadata().getName();
                boolean database = DATABASES.containsKey(tool.key());
                if (where != null && (isWorkspace(where) || (database && owner == Owner.A8S && "databases".equals(where)))) {
                    if (database) {
                        running.add(new RunningItem(DATABASES.get(tool.key()) + " database", name, where));
                    } else if ("argocd".equals(tool.key()) && running.stream().noneMatch(r -> where.equals(r.namespace()))) {
                        running.add(new RunningItem("Project", name, where));
                    }
                } else {
                    usedBy.add(namespace != null ? namespace + "/" + name : name);
                }
            }
            if (!installed) continue;
            volumes.stream().filter(pv -> isStoredBy(pv, tool.key())).map(ClusterToolCleaner::claimOf)
                    .filter(claim -> !claim.startsWith(A8S_NAMESPACE + "/")).forEach(usedBy::add);

            if (owner == Owner.SOMEONE_ELSE) {
                keep.add(new ToolItem(tool.key(), tool.name(), "It was not installed by A8S."));
            } else if (!usedBy.isEmpty()) {
                keep.add(new ToolItem(tool.key(), tool.name(), "Still used by " + shorten(usedBy) + "."));
            } else if (owner == Owner.UNKNOWN) {
                confirm.add(new ToolItem(tool.key(), tool.name(), "A8S cannot tell who installed it."));
            } else {
                remove.add(new ToolItem(tool.key(), tool.name(), null));
            }
        }

        List<String> emptyWorkspaces = namespaces.stream()
                .filter(ns -> isWorkspace(ns) && running.stream().noneMatch(r -> ns.equals(r.namespace())))
                .filter(ns -> createdByA8s(client, ns)).toList();
        if (!emptyWorkspaces.isEmpty()) {
            remove.add(new ToolItem("workspaces", "Empty workspace namespaces", shorten(emptyWorkspaces)));
        }
        remove.add(new ToolItem(CORE.key(), CORE.name(), null));
        downMachines(client).forEach(machine -> keep.add(new ToolItem("machine/" + machine, machine,
                "This machine is down, so A8S removes its tools without waiting for it. A line with # a8s-bridge can stay in its /etc/hosts.")));

        List<String> warnings = new ArrayList<>();
        List<String> sites = sitesBehindTraefik(client);
        if (!sites.isEmpty()) {
            warnings.add("These sites use the Traefik that A8S installed and will stop working: " + shorten(sites) + ".");
        }
        String message = running.isEmpty() ? null
                : "Projects or databases are still on this cluster. Delete them first, then remove the cluster.";
        return new ClusterRemovalPlan(running.isEmpty(), true, message, running, remove, confirm, keep, warnings);
    }

    /**
     * Machines that stopped reporting. One that still reports but is not ready is not down: it can finish its pods.
     */
    private static Set<String> downMachines(KubernetesClient client) {
        Set<String> down = new LinkedHashSet<>();
        for (Node node : client.nodes().list().getItems()) {
            if (node.getStatus() != null && node.getStatus().getConditions() != null && node.getStatus().getConditions().stream()
                    .anyMatch(c -> "Ready".equals(c.getType()) && "Unknown".equals(c.getStatus()))) {
                down.add(node.getMetadata().getName());
            }
        }
        return down;
    }

    private List<RunningItem> contentsOf(KubernetesClient client, String namespace) {
        List<RunningItem> items = new ArrayList<>();
        addAll(items, "App", client.apps().deployments().inNamespace(namespace).list().getItems());
        addAll(items, "App", client.apps().statefulSets().inNamespace(namespace).list().getItems());
        addAll(items, "App", client.apps().daemonSets().inNamespace(namespace).list().getItems());
        addAll(items, "Scheduled job", client.batch().v1().cronjobs().inNamespace(namespace).list().getItems());
        addAll(items, "Job", client.batch().v1().jobs().inNamespace(namespace).list().getItems());
        addAll(items, "Pod", client.pods().inNamespace(namespace).list().getItems());
        addAll(items, "Stored data", client.persistentVolumeClaims().inNamespace(namespace).list().getItems());
        return items;
    }

    /** Skips what another object manages: a pod of a deployment, or a stateful set of a database. */
    private static void addAll(List<RunningItem> items, String kind, List<? extends HasMetadata> found) {
        for (HasMetadata item : found) {
            if (item.getMetadata().getOwnerReferences() == null || item.getMetadata().getOwnerReferences().isEmpty()) {
                items.add(new RunningItem(kind, item.getMetadata().getName(), item.getMetadata().getNamespace()));
            }
        }
    }

    private List<GenericKubernetesResource> customResources(KubernetesClient client, Tool tool) {
        if ("longhorn".equals(tool.key())) return List.of(); // its own bookkeeping; volumes tell who uses it
        List<GenericKubernetesResource> found = new ArrayList<>();
        for (ResourceDefinitionContext type : installedTypes(client, tool)) {
            if (BY_PRODUCTS.contains(type.getPlural())) continue;
            listAll(client, type).stream()
                    .filter(item -> !madeByA8s(item)).forEach(item -> {
                        item.setKind(type.getKind());
                        found.add(item);
                    });
        }
        return found;
    }

    private static List<GenericKubernetesResource> listAll(KubernetesClient client, ResourceDefinitionContext type) {
        try {
            return client.genericKubernetesResources(type).inAnyNamespace().list().getItems();
        } catch (KubernetesClientException ex) {
            if (ex.getCode() != 404) throw ex;
            // Still announced but no longer served: a type that is being deleted has nothing left to protect.
            CustomResourceDefinition crd = client.apiextensions().v1().customResourceDefinitions()
                    .withName(type.getPlural() + "." + type.getGroup()).get();
            if (crd == null || crd.getMetadata().getDeletionTimestamp() != null) return List.of();
            throw ex;
        }
    }

    private static boolean madeByA8s(HasMetadata item) {
        return item.getMetadata().getName().startsWith("a8s-") || hasA8sLabel(item);
    }

    /** Reads the small discovery documents instead of the CRDs, which can be megabytes each. */
    private List<ResourceDefinitionContext> installedTypes(KubernetesClient client, Tool tool) {
        List<ResourceDefinitionContext> types = new ArrayList<>();
        tool.crds().forEach((group, plurals) -> {
            var apiGroup = client.getApiGroup(group);
            if (apiGroup == null || apiGroup.getPreferredVersion() == null) return;
            var resources = client.getApiResources(apiGroup.getPreferredVersion().getGroupVersion());
            if (resources == null) return;
            for (APIResource resource : resources.getResources()) {
                if (resource.getName().contains("/")) continue;
                if (!plurals.isEmpty() && !plurals.contains(resource.getName())) continue;
                types.add(new ResourceDefinitionContext.Builder().withGroup(group)
                        .withVersion(apiGroup.getPreferredVersion().getVersion()).withKind(resource.getKind())
                        .withPlural(resource.getName()).withNamespaced(Boolean.TRUE.equals(resource.getNamespaced())).build());
            }
        });
        return types;
    }

    @SuppressWarnings("unchecked")
    private static String destinationOf(GenericKubernetesResource application) {
        Object spec = application.getAdditionalProperties().get("spec");
        Object destination = spec instanceof Map<?, ?> s ? ((Map<String, Object>) s).get("destination") : null;
        Object namespace = destination instanceof Map<?, ?> d ? ((Map<String, Object>) d).get("namespace") : null;
        return namespace != null ? namespace.toString() : application.getMetadata().getNamespace();
    }

    private List<String> sitesBehindTraefik(KubernetesClient client) {
        if (client.apps().daemonSets().inNamespace(A8S_NAMESPACE).withName("traefik-ingress").get() == null) return List.of();
        Set<String> ours = new LinkedHashSet<>(SHARED_NAMESPACES);
        withCore().forEach(tool -> ours.add(tool.namespace()));
        return client.network().v1().ingresses().inAnyNamespace().list().getItems().stream()
                .filter(ingress -> "traefik".equals(classOf(ingress)))
                .filter(ingress -> !ours.contains(ingress.getMetadata().getNamespace())
                        && !isWorkspace(ingress.getMetadata().getNamespace()))
                .map(ingress -> ingress.getMetadata().getNamespace() + "/" + ingress.getMetadata().getName()).toList();
    }

    private static String classOf(Ingress ingress) {
        if (ingress.getSpec() != null && ingress.getSpec().getIngressClassName() != null) {
            return ingress.getSpec().getIngressClassName();
        }
        Map<String, String> annotations = ingress.getMetadata().getAnnotations();
        return annotations != null ? annotations.get("kubernetes.io/ingress.class") : null;
    }

    // ------------------------------------------------------------------
    // Who installed it
    // ------------------------------------------------------------------

    private boolean isInstalled(KubernetesClient client, Tool tool) {
        for (String deployment : tool.deployments()) {
            if (client.apps().deployments().inNamespace(tool.namespace()).withName(deployment).get() != null) return true;
        }
        // The argocd namespace also exists for the agent alone, and kube-system always does.
        if (tool.ownNamespace() && !"argocd".equals(tool.key())
                && client.namespaces().withName(tool.namespace()).get() != null) return true;
        for (String role : tool.roles()) {
            if (client.rbac().clusterRoles().withName(role).get() != null) return true;
        }
        return false;
    }

    private boolean hasRemovableTypes(KubernetesClient client, Map<String, String> record, Tool tool) {
        return installedTypes(client, tool).stream()
                .anyMatch(type -> !ALREADY_THERE.equals(record.get("crds." + type.getGroup())));
    }

    private Owner ownerOf(KubernetesClient client, Map<String, String> record, Tool tool) {
        String recorded = record.get("tool." + tool.key());
        if (BY_A8S.equals(recorded)) return Owner.A8S;
        if (ALREADY_THERE.equals(recorded)) return Owner.SOMEONE_ELSE;
        if ("argocd".equals(tool.key())) {
            Namespace ns = client.namespaces().withName("argocd").get();
            if (ns != null && ns.getMetadata().getLabels() != null
                    && "true".equals(ns.getMetadata().getLabels().get("a8s.istad.co/installed-argocd"))) return Owner.A8S;
        }
        if (tool.viaHelm()) return Owner.UNKNOWN;
        for (String name : tool.deployments()) {
            Deployment deployment = client.apps().deployments().inNamespace(tool.namespace()).withName(name).get();
            if (deployment != null) return ownerOf(deployment);
        }
        for (String name : tool.roles()) {
            ClusterRole role = client.rbac().clusterRoles().withName(name).get();
            if (role != null) return ownerOf(role);
        }
        return Owner.A8S; // an empty namespace; its contents are checked again before it is deleted
    }

    /** Kubernetes remembers which program applied each object; A8S applies as "fabric8". */
    static Owner ownerOf(HasMetadata item) {
        boolean byA8s = hasA8sLabel(item);
        boolean byOthers = false;
        List<ManagedFieldsEntry> writers = item.getMetadata().getManagedFields();
        for (ManagedFieldsEntry writer : writers != null ? writers : List.<ManagedFieldsEntry>of()) {
            if (writer.getSubresource() != null && !writer.getSubresource().isBlank()) continue;
            String name = writer.getManager() != null ? writer.getManager() : "";
            if ("fabric8".equals(name) && "Apply".equals(writer.getOperation())) {
                byA8s = true;
            } else if (NOT_INSTALLERS.stream().noneMatch(name::startsWith)) {
                byOthers = true;
            }
        }
        if (!byA8s) return Owner.SOMEONE_ELSE;
        return byOthers ? Owner.UNKNOWN : Owner.A8S;
    }

    private static boolean hasA8sLabel(HasMetadata item) {
        Map<String, String> labels = item.getMetadata().getLabels();
        if (labels == null) return false;
        String managedBy = labels.get("app.kubernetes.io/managed-by");
        return "a8s-platform".equals(labels.get("app.kubernetes.io/part-of"))
                || "a8s-cluster".equals(managedBy) || "a8s-platform".equals(managedBy);
    }

    private boolean createdByA8s(KubernetesClient client, String namespace) {
        return WORKSPACE_NAMESPACE.matcher(namespace).matches()
                || client.secrets().inNamespace(namespace).list().getItems().stream().anyMatch(ClusterToolCleaner::hasA8sLabel);
    }

    // ------------------------------------------------------------------
    // Removing
    // ------------------------------------------------------------------

    /**
     * Removes the planned tools and then checks that each one is really gone. The A8S agent goes last, and only
     * when nothing is left over, so a failed removal can be tried again.
     *
     * @param beforeAgent last step that must succeed while the agent is still there; returns what is left, or null
     */
    ClusterCleanupResult clean(KubernetesClient client, ClusterAggregate cluster, Set<String> confirmed,
                               HelmUninstaller helm, Supplier<String> beforeAgent, Consumer<String> emit) {
        ClusterRemovalPlan plan = plan(client, cluster);
        if (!plan.canRemove()) throw new ClusterRemovalBlockedException(plan);

        Set<String> chosen = new LinkedHashSet<>();
        plan.toRemove().forEach(item -> chosen.add(item.key()));
        plan.needsConfirmation().stream().map(ToolItem::key).filter(confirmed::contains).forEach(chosen::add);
        List<Tool> tools = TOOLS.stream().filter(tool -> chosen.contains(tool.key())).toList();

        // Remember the decision, so a retry does not ask again about a half-removed tool.
        Map<String, String> record = readRecord(client);
        Map<String, String> decided = new LinkedHashMap<>();
        tools.stream().filter(tool -> !record.containsKey("tool." + tool.key()))
                .forEach(tool -> decided.put("tool." + tool.key(), BY_A8S));
        writeRecord(client, record, decided);

        Run run = new Run(client, record, emit);
        plan.toKeep().forEach(item -> run.kept.add(item.name() + ": " + item.reason()));
        plan.needsConfirmation().stream().filter(item -> !chosen.contains(item.key()))
                .forEach(item -> run.kept.add(item.name() + ": you chose to keep it."));

        List<Tool> removing = new ArrayList<>(tools);
        removing.add(CORE);
        Map<String, Tool> crds = new LinkedHashMap<>();
        for (Tool tool : removing) {
            for (ResourceDefinitionContext type : installedTypes(client, tool)) {
                crds.put(type.getPlural() + "." + type.getGroup(), tool);
            }
        }

        run.step("Traefik and monitoring", () -> removeCoreExceptAgent(run));
        for (Tool tool : tools) {
            run.step(tool.name(), () -> removeTool(run, tool, helm));
        }
        for (String namespace : SHARED_NAMESPACES) {
            run.step("namespace " + namespace, () -> removeNamespaceIfOurs(run, namespace));
        }
        plan.toRemove().stream().filter(item -> "workspaces".equals(item.key())).findFirst().ifPresent(item ->
                run.step(item.name(), () -> removeEmptyWorkspaces(run)));
        run.waitUntilGone();

        // CRDs last: deleting one also deletes every resource of that type.
        run.step("resource types", () -> crds.forEach((name, tool) -> removeCrd(run, name, tool)));
        run.step("default storage class", () -> restoreDefaultStorageClass(client, record));
        run.waitUntilGone();

        List<String> leftovers = run.leftovers();
        String unfinished = beforeAgent.get();
        if (unfinished != null) leftovers.add(unfinished);
        if (leftovers.isEmpty()) {
            try {
                emit.accept("Removing the A8S agent...");
                run.letGoOfDownMachines(); // afterwards nobody could
                removeAgent(client);
            } catch (Exception ex) {
                leftovers.add("A8S agent (" + ex.getMessage() + ")");
            }
        }
        return new ClusterCleanupResult(List.copyOf(leftovers), List.copyOf(run.kept));
    }

    private void removeCoreExceptAgent(Run run) {
        KubernetesClient client = run.client;
        var deployments = client.apps().deployments().inNamespace(A8S_NAMESPACE);
        deployments.list().getItems().stream().map(d -> d.getMetadata().getName())
                .filter(name -> !"a8s-agent".equals(name))
                .forEach(name -> run.delete("deployment " + name, deployments.withName(name)));
        var daemonSets = client.apps().daemonSets().inNamespace(A8S_NAMESPACE);
        daemonSets.list().getItems().forEach(d ->
                run.delete("daemon set " + d.getMetadata().getName(), daemonSets.withName(d.getMetadata().getName())));
        var statefulSets = client.apps().statefulSets().inNamespace(A8S_NAMESPACE);
        statefulSets.list().getItems().forEach(s ->
                run.delete("stateful set " + s.getMetadata().getName(), statefulSets.withName(s.getMetadata().getName())));
        // Before the storage goes: a volume whose driver is gone can never be released.
        var claims = client.persistentVolumeClaims().inNamespace(A8S_NAMESPACE);
        claims.list().getItems().forEach(c ->
                run.delete("volume " + c.getMetadata().getName(), claims.withName(c.getMetadata().getName())));
        run.waitUntil(() -> client.persistentVolumes().list().getItems().stream()
                .noneMatch(pv -> claimOf(pv).startsWith(A8S_NAMESPACE + "/")));

        run.deleteIfOurs("ingress class traefik", client.network().v1().ingressClasses().withName("traefik"), false);
        removeRoles(run, CORE, false);

        var argocd = client.apps().deployments().inNamespace("argocd");
        run.delete("Argo CD agent", argocd.withName("argocd-agent"));
        ClusterBridge.removeParts(client);
        run.delete("bridge to Argo CD and Harbor", client.namespaces().withName(ClusterBridge.NAMESPACE));
        client.secrets().inNamespace("argocd").withName("argocd-agent-client-tls").delete();
        client.secrets().inNamespace("argocd").withName("argocd-agent-credentials").delete();
        client.serviceAccounts().inNamespace("argocd").withName("argocd-agent-agent").delete();
        // Connecting copied A8S's own Git credentials here. They must not stay behind in the owner's Argo CD.
        var secrets = client.secrets().inNamespace("argocd");
        secrets.withLabel("a8s.istad.co/managed-by", "a8s-cluster").list().getItems().stream()
                .filter(secret -> Set.of("repo-creds", "repository").contains(
                        String.valueOf(secret.getMetadata().getLabels().get("argocd.argoproj.io/secret-type"))))
                .map(secret -> secret.getMetadata().getName())
                .forEach(name -> run.delete("copied Git credentials " + name, secrets.withName(name)));
    }

    private void removeTool(Run run, Tool tool, HelmUninstaller helm) {
        KubernetesClient client = run.client;
        switch (tool.key()) {
            case "kyverno" -> {
                removeWebhooks(run, "kyverno-"); // first, or they block the deletions that follow
                uninstallChart(run, helm, tool);
                removeRolesOf(run, "kyverno");
            }
            case "falco" -> {
                uninstallChart(run, helm, tool);
                removeRolesOf(run, "falco");
            }
            case "longhorn" -> removeLonghorn(run, helm, tool);
            case "metrics-server" -> {
                run.deleteIfOurs("metrics API", client.apiServices().withName("v1beta1.metrics.k8s.io"), true);
                var system = "kube-system";
                run.deleteIfOurs("service metrics-server", client.services().inNamespace(system).withName("metrics-server"), true);
                run.deleteIfOurs("role binding metrics-server-auth-reader",
                        client.rbac().roleBindings().inNamespace(system).withName("metrics-server-auth-reader"), true);
                run.deleteIfOurs("cluster role binding metrics-server:system:auth-delegator",
                        client.rbac().clusterRoleBindings().withName("metrics-server:system:auth-delegator"), true);
            }
            case "postgres-operator" -> {
                var admission = client.admissionRegistration().v1();
                run.deleteIfOurs("webhook cnpg-mutating-webhook-configuration",
                        admission.mutatingWebhookConfigurations().withName("cnpg-mutating-webhook-configuration"), true);
                run.deleteIfOurs("webhook cnpg-validating-webhook-configuration",
                        admission.validatingWebhookConfigurations().withName("cnpg-validating-webhook-configuration"), true);
            }
            case "cert-manager" -> installedTypes(client, tool).stream()
                    .filter(type -> "clusterissuers".equals(type.getPlural()))
                    .forEach(type -> client.genericKubernetesResources(type).list().getItems().stream()
                            .filter(ClusterToolCleaner::hasA8sLabel)
                            .forEach(issuer -> run.delete("certificate issuer " + issuer.getMetadata().getName(),
                                    client.genericKubernetesResources(type).withName(issuer.getMetadata().getName()))));
            case "local-path" -> {
                run.deleteIfOurs("storage class a8s-local-storage",
                        client.storage().v1().storageClasses().withName("a8s-local-storage"), true);
                run.deleteIfOurs("storage class local-path",
                        client.storage().v1().storageClasses().withName("local-path"), true);
            }
            default -> { }
        }
        for (String name : tool.deployments()) {
            run.deleteIfOurs("deployment " + name,
                    client.apps().deployments().inNamespace(tool.namespace()).withName(name), true);
        }
        removeRoles(run, tool, true);
        if (tool.viaHelm()) {
            removeNamespace(run, tool.namespace());
        } else if (tool.ownNamespace()) {
            removeNamespaceIfOurs(run, tool.namespace());
        }
    }

    private void removeRoles(Run run, Tool tool, boolean trusted) {
        for (String role : tool.roles()) {
            // Bindings do not always share the role's name.
            run.client.rbac().clusterRoleBindings().list().getItems().stream()
                    .filter(binding -> role.equals(binding.getRoleRef().getName()))
                    .map(binding -> binding.getMetadata().getName())
                    .forEach(name -> run.deleteIfOurs("cluster role binding " + name,
                            run.client.rbac().clusterRoleBindings().withName(name), trusted));
            run.deleteIfOurs("cluster role " + role, run.client.rbac().clusterRoles().withName(role), trusted);
            if (!tool.ownNamespace()) {
                String account = role.startsWith("system:") ? role.substring("system:".length()) : role;
                run.deleteIfOurs("service account " + account, run.client.serviceAccounts()
                        .inNamespace(tool.namespace()).withName(account), trusted);
            }
        }
    }

    private void removeRolesOf(Run run, String release) {
        var rbac = run.client.rbac();
        rbac.clusterRoleBindings().withLabel("app.kubernetes.io/instance", release).list().getItems().forEach(b ->
                run.delete("cluster role binding " + b.getMetadata().getName(), rbac.clusterRoleBindings().withName(b.getMetadata().getName())));
        rbac.clusterRoles().withLabel("app.kubernetes.io/instance", release).list().getItems().forEach(r ->
                run.delete("cluster role " + r.getMetadata().getName(), rbac.clusterRoles().withName(r.getMetadata().getName())));
    }

    private void removeWebhooks(Run run, String prefix) {
        var admission = run.client.admissionRegistration().v1();
        admission.validatingWebhookConfigurations().list().getItems().stream().map(w -> w.getMetadata().getName())
                .filter(name -> name.startsWith(prefix))
                .forEach(name -> run.delete("webhook " + name, admission.validatingWebhookConfigurations().withName(name)));
        admission.mutatingWebhookConfigurations().list().getItems().stream().map(w -> w.getMetadata().getName())
                .filter(name -> name.startsWith(prefix))
                .forEach(name -> run.delete("webhook " + name, admission.mutatingWebhookConfigurations().withName(name)));
    }

    /** @return false when Helm could not do it; the direct deletions that follow cover that case */
    private boolean uninstallChart(Run run, HelmUninstaller helm, Tool tool) {
        try {
            helm.uninstall(tool.key(), tool.namespace(), "180s");
            return true;
        } catch (Exception ex) {
            log.warn("Helm could not uninstall '{}', deleting it directly: {}", tool.key(), ex.getMessage());
            run.emit.accept("Helm could not uninstall " + tool.name() + "; deleting it directly.");
            return false;
        }
    }

    private void removeLonghorn(Run run, HelmUninstaller helm, Tool tool) {
        KubernetesClient client = run.client;
        List<ResourceDefinitionContext> types = installedTypes(client, tool);
        // Longhorn refuses to be uninstalled until this is set.
        types.stream().filter(type -> "settings".equals(type.getPlural())).findFirst().ifPresent(type -> {
            var flag = client.genericKubernetesResources(type).inNamespace(tool.namespace()).withName("deleting-confirmation-flag");
            GenericKubernetesResource setting = flag.get();
            if (setting != null) {
                setting.getAdditionalProperties().put("value", "true");
                setting.getMetadata().setManagedFields(null);
                setting.getMetadata().setResourceVersion(null);
                client.genericKubernetesResources(type).inNamespace(tool.namespace()).resource(setting)
                        .forceConflicts().serverSideApply();
            }
        });
        boolean uninstalled = uninstallChart(run, helm, tool);
        removeWebhooks(run, "longhorn-webhook-");
        if (!uninstalled) {
            // Stop its controllers first: while they run, they put the finalizers back. Once they are gone,
            // nothing else would ever finish these deletions.
            var apps = client.apps();
            apps.daemonSets().inNamespace(tool.namespace()).list().getItems().forEach(d -> run.delete(
                    "daemon set " + d.getMetadata().getName(),
                    apps.daemonSets().inNamespace(tool.namespace()).withName(d.getMetadata().getName())));
            apps.deployments().inNamespace(tool.namespace()).list().getItems().forEach(d -> run.delete(
                    "deployment " + d.getMetadata().getName(),
                    apps.deployments().inNamespace(tool.namespace()).withName(d.getMetadata().getName())));
            run.namespaces.add(tool.namespace());
            run.waitUntil(() -> client.pods().inNamespace(tool.namespace()).list().getItems().isEmpty());
            removeWebhooks(run, "longhorn-webhook-"); // they may have been put back meanwhile
            for (ResourceDefinitionContext type : types) {
                client.genericKubernetesResources(type).inNamespace(tool.namespace()).list().getItems().stream()
                        .filter(item -> item.getMetadata().getFinalizers() != null && !item.getMetadata().getFinalizers().isEmpty())
                        .forEach(item -> {
                            item.getMetadata().setFinalizers(Collections.emptyList());
                            client.genericKubernetesResources(type).inNamespace(tool.namespace()).resource(item).update();
                        });
            }
        }
        for (String name : List.of("longhorn", "longhorn-static")) {
            run.delete("storage class " + name, client.storage().v1().storageClasses().withName(name));
        }
        run.delete("storage driver driver.longhorn.io", client.storage().v1().csiDrivers().withName("driver.longhorn.io"));
        for (String name : List.of("longhorn-bind", "longhorn-support-bundle")) {
            run.delete("cluster role binding " + name, client.rbac().clusterRoleBindings().withName(name));
        }
        run.delete("cluster role longhorn-role", client.rbac().clusterRoles().withName("longhorn-role"));
    }

    private void removeNamespace(Run run, String name) {
        run.delete("namespace " + name, run.client.namespaces().withName(name));
    }

    /** Deletes a namespace A8S created, unless something that is not A8S's still lives in it. */
    private void removeNamespaceIfOurs(Run run, String name) {
        KubernetesClient client = run.client;
        if (client.namespaces().withName(name).get() == null) return;
        if (ALREADY_THERE.equals(run.record.get("namespace." + name))) {
            run.kept.add("Namespace " + name + ": it was there before A8S.");
            return;
        }
        List<HasMetadata> contents = new ArrayList<>();
        contents.addAll(client.apps().deployments().inNamespace(name).list().getItems());
        contents.addAll(client.apps().statefulSets().inNamespace(name).list().getItems());
        contents.addAll(client.apps().daemonSets().inNamespace(name).list().getItems());
        contents.addAll(client.batch().v1().cronjobs().inNamespace(name).list().getItems());
        contents.addAll(client.persistentVolumeClaims().inNamespace(name).list().getItems());
        List<String> others = contents.stream().filter(item -> item.getMetadata().getDeletionTimestamp() == null)
                .filter(item -> ownerOf(item) == Owner.SOMEONE_ELSE)
                .map(item -> item.getMetadata().getName()).toList();
        if (others.isEmpty()) {
            removeNamespace(run, name);
        } else {
            run.kept.add("Namespace " + name + ": it also holds " + shorten(others) + ".");
        }
    }

    private void removeEmptyWorkspaces(Run run) {
        for (Namespace ns : run.client.namespaces().list().getItems()) {
            String name = ns.getMetadata().getName();
            if (isWorkspace(name) && createdByA8s(run.client, name) && contentsOf(run.client, name).isEmpty()) {
                removeNamespace(run, name);
            }
        }
    }

    private void removeCrd(Run run, String name, Tool tool) {
        var resource = run.client.apiextensions().v1().customResourceDefinitions().withName(name);
        CustomResourceDefinition crd = resource.get();
        if (crd == null) return;
        String group = crd.getSpec().getGroup();
        if (ALREADY_THERE.equals(run.record.get("crds." + group))) {
            run.kept.add("Resource type " + name + ": it was there before A8S.");
            return;
        }
        if (tool.viaHelm()) {
            run.delete("resource type " + name, resource);
            return;
        }
        String version = crd.getSpec().getVersions().stream().filter(v -> Boolean.TRUE.equals(v.getStorage()))
                .map(v -> v.getName()).findFirst().orElse(crd.getSpec().getVersions().get(0).getName());
        ResourceDefinitionContext type = new ResourceDefinitionContext.Builder().withGroup(group).withVersion(version)
                .withKind(crd.getSpec().getNames().getKind()).withPlural(crd.getSpec().getNames().getPlural())
                .withNamespaced("Namespaced".equals(crd.getSpec().getScope())).build();
        if (!run.client.genericKubernetesResources(type).inAnyNamespace().list().getItems().isEmpty()) {
            run.kept.add("Resource type " + name + ": it is still in use.");
            return;
        }
        run.deleteIfOurs("resource type " + name, resource, false);
    }

    /** Installing Longhorn took the default away from the user's own storage class; give it back. */
    private void restoreDefaultStorageClass(KubernetesClient client, Map<String, String> record) {
        String previous = record.get("default-storage-class");
        if (previous == null) return;
        List<StorageClass> classes = client.storage().v1().storageClasses().list().getItems();
        boolean hasDefault = classes.stream().anyMatch(ClusterToolCleaner::isDefault);
        if (!hasDefault && classes.stream().anyMatch(sc -> previous.equals(sc.getMetadata().getName()))) {
            client.storage().v1().storageClasses().withName(previous).edit(sc -> {
                Map<String, String> annotations = new LinkedHashMap<>(
                        sc.getMetadata().getAnnotations() != null ? sc.getMetadata().getAnnotations() : Map.of());
                annotations.put(DEFAULT_STORAGE_CLASS, "true");
                sc.getMetadata().setAnnotations(annotations);
                return sc;
            });
        }
    }

    /**
     * The agent carries this very connection, so its permissions cannot be revoked after it is gone. Making them
     * depend on its namespace lets Kubernetes delete them by itself.
     */
    private void removeAgent(KubernetesClient client) {
        Namespace ns = client.namespaces().withName(A8S_NAMESPACE).get();
        if (ns == null) return;
        var owner = new OwnerReferenceBuilder().withApiVersion("v1").withKind("Namespace")
                .withName(A8S_NAMESPACE).withUid(ns.getMetadata().getUid()).build();
        for (String name : List.of("a8s-agent-rolebinding", "a8s-agent-cluster-admin")) {
            var binding = client.rbac().clusterRoleBindings().withName(name);
            if (binding.get() != null) {
                binding.edit(b -> {
                    b.getMetadata().setOwnerReferences(List.of(owner));
                    return b;
                });
            }
        }
        var role = client.rbac().clusterRoles().withName("a8s-agent-role");
        if (role.get() != null) {
            role.edit(r -> {
                r.getMetadata().setOwnerReferences(List.of(owner));
                return r;
            });
        }
        client.namespaces().withName(A8S_NAMESPACE).delete();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static List<Tool> withCore() {
        List<Tool> all = new ArrayList<>(TOOLS);
        all.add(CORE);
        return all;
    }

    private static boolean isWorkspace(String namespace) {
        return namespace != null && namespace.startsWith("ws-");
    }

    private static boolean isDefault(StorageClass storageClass) {
        Map<String, String> annotations = storageClass.getMetadata().getAnnotations();
        return annotations != null && "true".equals(annotations.get(DEFAULT_STORAGE_CLASS));
    }

    private static boolean isStoredBy(PersistentVolume volume, String toolKey) {
        if (volume.getSpec() == null) return false;
        if ("longhorn".equals(toolKey)) {
            return volume.getSpec().getCsi() != null && "driver.longhorn.io".equals(volume.getSpec().getCsi().getDriver());
        }
        Map<String, String> annotations = volume.getMetadata().getAnnotations();
        return "local-path".equals(toolKey) && annotations != null
                && "rancher.io/local-path".equals(annotations.get("pv.kubernetes.io/provisioned-by"));
    }

    private static String claimOf(PersistentVolume volume) {
        var claim = volume.getSpec() != null ? volume.getSpec().getClaimRef() : null;
        return claim != null ? claim.getNamespace() + "/" + claim.getName() : volume.getMetadata().getName();
    }

    private static String shorten(Collection<String> names) {
        List<String> distinct = names.stream().distinct().toList();
        String shown = String.join(", ", distinct.subList(0, Math.min(5, distinct.size())));
        return distinct.size() > 5 ? shown + " and " + (distinct.size() - 5) + " more" : shown;
    }

    private boolean waitFor(Supplier<Boolean> done) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            try {
                if (done.get()) return true;
            } catch (Exception ex) {
                log.debug("Check failed, trying again: {}", ex.getMessage());
            }
            if (System.nanoTime() >= deadline) return false;
            try {
                Thread.sleep(poll);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** One removal: what it deleted, so it can check, and what it kept, so it can say so. */
    private final class Run {
        private final KubernetesClient client;
        private final Map<String, String> record;
        private final Consumer<String> emit;
        private final Set<String> kept = new LinkedHashSet<>();
        private final Map<String, Resource<?>> deleted = new LinkedHashMap<>();
        private final Map<String, String> failed = new LinkedHashMap<>();

        /** Machines that cannot confirm that a pod has ended, and the namespaces whose pods must go. */
        private final Set<String> down;
        private final Set<String> namespaces = new LinkedHashSet<>(List.of(A8S_NAMESPACE, ClusterBridge.NAMESPACE));

        private Run(KubernetesClient client, Map<String, String> record, Consumer<String> emit) {
            this.client = client;
            this.record = record;
            this.emit = emit;
            this.down = downMachines(client);
        }

        private void waitUntil(Supplier<Boolean> done) {
            waitFor(() -> {
                letGoOfDownMachines();
                return done.get();
            });
        }

        /**
         * Kubernetes keeps a deleted pod until its machine confirms that it ended. A machine that is down never does,
         * and that would hold up the whole namespace. Pods on machines that are up always end by themselves.
         */
        private void letGoOfDownMachines() {
            if (down.isEmpty()) return;
            Set<String> going = new LinkedHashSet<>(namespaces);
            client.namespaces().list().getItems().stream().filter(ns -> ns.getMetadata().getDeletionTimestamp() != null)
                    .forEach(ns -> going.add(ns.getMetadata().getName()));
            client.pods().inAnyNamespace().list().getItems().stream()
                    .filter(pod -> pod.getMetadata().getDeletionTimestamp() != null)
                    .filter(pod -> pod.getSpec() != null && down.contains(pod.getSpec().getNodeName()))
                    .filter(pod -> going.contains(pod.getMetadata().getNamespace()))
                    .forEach(pod -> client.pods().inNamespace(pod.getMetadata().getNamespace())
                            .withName(pod.getMetadata().getName()).withGracePeriod(0).delete());
        }

        private void step(String name, Runnable action) {
            emit.accept("Removing " + name + "...");
            try {
                action.run();
            } catch (Exception ex) {
                log.warn("Removing {} failed: {}", name, ex.getMessage());
                emit.accept("WARN: " + name + ": " + ex.getMessage());
                failed.put(name, ex.getMessage());
            }
        }

        private void delete(String label, Resource<?> resource) {
            if (resource.get() == null) return;
            deleted.put(label, resource);
            resource.delete();
        }

        /** @param trusted the tool is known to be A8S's, so an object others also wrote to may go as well */
        private void deleteIfOurs(String label, Resource<? extends HasMetadata> resource, boolean trusted) {
            HasMetadata item = resource.get();
            if (item == null) return;
            Owner owner = ownerOf(item);
            if (owner == Owner.A8S || (trusted && owner == Owner.UNKNOWN)) {
                deleted.put(label, resource);
                resource.delete();
            } else {
                kept.add(Character.toUpperCase(label.charAt(0)) + label.substring(1) + ": it was not installed by A8S.");
            }
        }

        private void waitUntilGone() {
            waitUntil(() -> deleted.values().stream().allMatch(resource -> resource.get() == null));
        }

        private List<String> leftovers() {
            List<String> left = new ArrayList<>();
            deleted.forEach((label, resource) -> {
                try {
                    if (resource.get() != null) left.add(label);
                } catch (Exception ex) {
                    left.add(label + " (could not be checked)");
                }
            });
            failed.forEach((name, reason) -> left.add(name + " (" + reason + ")"));
            return left;
        }
    }
}

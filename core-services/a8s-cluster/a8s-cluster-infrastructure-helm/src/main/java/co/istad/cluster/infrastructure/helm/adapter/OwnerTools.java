package co.istad.cluster.infrastructure.helm.adapter;

import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Finds the tools a cluster's owner already runs. It looks at the images that are really in use, in every
 * namespace, because owners choose their own names. A8S uses these tools and never installs over them.
 */
final class OwnerTools {

    static final String TRAEFIK = "traefik";
    static final String LONGHORN = "longhorn";
    static final String LOCAL_PATH = "local-path";
    static final String CERT_MANAGER = "cert-manager";
    static final String POSTGRES = "postgres-operator";
    static final String REDIS = "redis-operator";
    static final String MONGODB = "mongodb-operator";
    static final String MYSQL = "mysql-operator";
    static final String CASSANDRA = "cassandra-operator";
    /** Argo CD outside the namespace "argocd", where A8S looks for it. */
    static final String ARGOCD = "argocd";
    /** Something other than Traefik that already receives web traffic on the servers. */
    static final String WEB_PORTS = "web-ports";

    private static final Map<String, String> IMAGES = Map.of(
            "traefik", TRAEFIK,
            "longhorn-manager", LONGHORN,
            "local-path-provisioner", LOCAL_PATH,
            "cert-manager-controller", CERT_MANAGER,
            "cloudnative-pg", POSTGRES,
            "redis-operator", REDIS,
            "percona-server-mongodb-operator", MONGODB,
            "percona-xtradb-cluster-operator", MYSQL,
            "k8ssandra-operator", CASSANDRA,
            "argocd", ARGOCD);

    private OwnerTools() {}

    /** @return tool to "namespace/name" of the owner's own copy; throws when the cluster cannot be read */
    static Map<String, String> find(KubernetesClient client) {
        Map<String, String> found = new LinkedHashMap<>();
        client.apps().deployments().inAnyNamespace().list().getItems()
                .forEach(item -> inspect(found, item, item.getSpec() != null ? item.getSpec().getTemplate() : null));
        client.apps().daemonSets().inAnyNamespace().list().getItems()
                .forEach(item -> inspect(found, item, item.getSpec() != null ? item.getSpec().getTemplate() : null));
        client.apps().statefulSets().inAnyNamespace().list().getItems()
                .forEach(item -> inspect(found, item, item.getSpec() != null ? item.getSpec().getTemplate() : null));
        return found;
    }

    private static void inspect(Map<String, String> found, HasMetadata workload, PodTemplateSpec template) {
        PodSpec pod = template != null ? template.getSpec() : null;
        if (pod == null || pod.getContainers() == null) return;
        // An object both sides wrote to started as A8S's own, so only a clear "not ours" counts as the owner's.
        if (ClusterToolCleaner.ownerOf(workload) != ClusterToolCleaner.Owner.SOMEONE_ELSE) return;
        String where = workload.getMetadata().getNamespace() + "/" + workload.getMetadata().getName();
        for (Container container : pod.getContainers()) {
            String image = nameOf(container.getImage());
            IMAGES.forEach((name, tool) -> {
                // Mirrors add a prefix, such as K3s's "mirrored-library-traefik".
                if (!image.equals(name) && !image.endsWith("-" + name)) return;
                // In its usual namespace it is already recognised, and A8S can work with it.
                if (tool.equals(ARGOCD) && "argocd".equals(workload.getMetadata().getNamespace())) return;
                found.putIfAbsent(tool, where);
            });
            boolean onHost = Boolean.TRUE.equals(pod.getHostNetwork());
            boolean web = container.getPorts() != null && container.getPorts().stream().anyMatch(port ->
                    isWebPort(port.getHostPort()) || (onHost && isWebPort(port.getContainerPort())));
            if (web) found.putIfAbsent(WEB_PORTS, where);
        }
    }

    /** Most ports are not reserved on the server, and then this is null. */
    private static boolean isWebPort(Integer port) {
        return port != null && (port == 80 || port == 443);
    }

    /** "ghcr.io/org/name:1.2@sha256:..." to "name" */
    private static String nameOf(String image) {
        if (image == null) return "";
        String path = image.split("@", 2)[0];
        return path.substring(path.lastIndexOf('/') + 1).split(":", 2)[0];
    }

    /** What the setup log says about one of the owner's tools. */
    static String describe(String tool, String where) {
        String using = "The owner already runs it as " + where + ". A8S uses it and does not change it.";
        return switch (tool) {
            case TRAEFIK -> using + " Databases can only be reached from outside if the owner adds their ports, such as 5432, to it.";
            case WEB_PORTS -> where + " already uses ports 80 and 443, so A8S cannot run Traefik. "
                    + "Apps are only reachable if the owner routes the ingress class 'traefik'.";
            case ARGOCD -> "The owner already runs Argo CD as " + where + ". A8S does not install a second one, "
                    + "but it can only deploy through an Argo CD in the namespace 'argocd'.";
            default -> using;
        };
    }

    private static final Map<String, String> COMPONENTS = Map.of(
            TRAEFIK, "IngressController", CERT_MANAGER, "CertManager",
            POSTGRES, "PostgresOperator", REDIS, "RedisOperator", MONGODB, "MongoOperator", MYSQL, "MySQLOperator",
            CASSANDRA, "CassandraOperator", LONGHORN, "Longhorn", ARGOCD, "ArgoCD");

    static boolean handlesWebTraffic(Map<String, String> owned) {
        return owned.containsKey(TRAEFIK) || owned.containsKey(WEB_PORTS);
    }

    /** The report name of a tool; two of them share "IngressController", and Traefik wins. */
    static String componentOf(String tool) {
        return switch (tool) {
            case WEB_PORTS -> "IngressController";
            case LOCAL_PATH -> "LocalStorage";
            default -> COMPONENTS.get(tool);
        };
    }
}

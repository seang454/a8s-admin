package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.service.port.output.AgentProxyPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.fabric8.zjsonpatch.JsonPatch;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Set;
import java.util.UUID;

/** An in-memory Kubernetes API behind the agent tunnel, so the real client code runs against it. */
class FakeKubernetes implements AgentProxyPort {

    static final ObjectMapper JSON = new ObjectMapper();
    final Map<String, ObjectNode> objects = new TreeMap<>();
    final List<String> writes = new ArrayList<>();
    final List<String> helm = new ArrayList<>();
    final Set<String> undeletable = new TreeSet<>();
    boolean online = true;
    boolean helmWorks = true;
    /** Where the agent's connection comes from. */
    String remoteIp;

    @Override
    public String getAgentRemoteIp(UUID clusterId) {
        return remoteIp;
    }

    /** The service address Argo CD answers on, e.g. "http:argocd-server:80". Any other one is reset. */
    String argoCd;
    /** What a proxied service answers, instead of a page. */
    String proxied;
    /** The same for one service: its name to the answer. Wins over "proxied". */
    final Map<String, String> services = new TreeMap<>();
    /** Path suffix to the status it answers, and how many times. */
    final Map<String, int[]> failing = new TreeMap<>();

    /** @param manager the program that applied it: "fabric8" is A8S */
    void add(String path, String kind, String manager, String extra) {
        try {
            ObjectNode node = (ObjectNode) JSON.readTree(extra == null ? "{}" : extra);
            String[] parts = path.split("/");
            boolean core = parts[1].equals("api");
            node.put("apiVersion", core ? parts[2] : parts[2] + "/" + parts[3]);
            node.put("kind", kind);
            ObjectNode meta = node.withObjectProperty("metadata");
            meta.put("name", parts[parts.length - 1]);
            meta.put("uid", UUID.nameUUIDFromBytes(path.getBytes()).toString());
            int ns = List.of(parts).indexOf("namespaces");
            if (ns > 0 && parts.length > ns + 2) meta.put("namespace", parts[ns + 1]);
            if (manager != null) mark(node, manager, "Apply");
            objects.put(path, node);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void mark(ObjectNode node, String manager, String operation) {
        ArrayNode writers = node.withObjectProperty("metadata").withArrayProperty("managedFields");
        for (JsonNode writer : writers) if (manager.equals(writer.path("manager").asText())) return;
        writers.addObject().put("manager", manager).put("operation", operation);
    }

    void namespace(String name) {
        add("/api/v1/namespaces/" + name, "Namespace", "someone", null);
    }

    void deployment(String namespace, String name, String manager) {
        add("/apis/apps/v1/namespaces/" + namespace + "/deployments/" + name, "Deployment", manager, null);
    }

    void role(String name, String manager) {
        add("/apis/rbac.authorization.k8s.io/v1/clusterroles/" + name, "ClusterRole", manager, null);
        add("/apis/rbac.authorization.k8s.io/v1/clusterrolebindings/" + name, "ClusterRoleBinding", manager,
                "{\"roleRef\":{\"apiGroup\":\"rbac.authorization.k8s.io\",\"kind\":\"ClusterRole\",\"name\":\"" + name + "\"}}");
    }

    void crd(String plural, String group, String kind, String manager) {
        add("/apis/apiextensions.k8s.io/v1/customresourcedefinitions/" + plural + "." + group, "CustomResourceDefinition", manager,
                """
                {"spec":{"group":"%s","scope":"Namespaced","names":{"plural":"%s","kind":"%s"},
                "versions":[{"name":"v1","served":true,"storage":true}]}}""".formatted(group, plural, kind));
    }

    boolean has(String suffix) {
        return objects.keySet().stream().anyMatch(path -> path.endsWith(suffix));
    }

    ObjectNode get(String suffix) {
        return objects.entrySet().stream().filter(e -> e.getKey().endsWith(suffix)).findFirst().orElseThrow().getValue();
    }

    @Override
    public boolean isAgentConnected(UUID clusterId) {
        return online;
    }

    @Override
    public HelmCommandResult executeHelmCommand(UUID clusterId, String action, String release, String namespace,
                                                String repoName, String repoUrl, String chart, String version, String timeout) {
        helm.add(action + " " + release);
        return new HelmCommandResult(helmWorks, helmWorks ? "" : "release: not found");
    }

    @Override
    public K8sApiResponse sendApiRequest(UUID clusterId, String method, String fullPath, String body, String contentType) {
        try {
            String path = fullPath.split("\\?")[0];
            String query = fullPath.contains("?") ? java.net.URLDecoder.decode(fullPath.substring(fullPath.indexOf('?') + 1), "UTF-8") : "";
            if (!method.equals("GET")) writes.add(method + " " + path);
            for (Map.Entry<String, int[]> fault : failing.entrySet()) {
                if (method.equals("GET") && path.endsWith(fault.getKey()) && fault.getValue()[1]-- > 0) {
                    return new K8sApiResponse(fault.getValue()[0], "{\"kind\":\"Status\",\"message\":\"etcd is slow\"}");
                }
            }
            if (path.contains("/services/") && path.contains("/proxy")) {
                for (Map.Entry<String, String> service : services.entrySet()) {
                    if (path.contains("/services/http:" + service.getKey() + ":")) return new K8sApiResponse(200, service.getValue());
                }
                if (proxied != null) return new K8sApiResponse(200, proxied);
                boolean answers = argoCd != null && path.contains("/services/" + argoCd + "/proxy");
                return answers ? new K8sApiResponse(200, path.endsWith("/healthz") ? "ok" : "<html>Argo CD</html>")
                        : new K8sApiResponse(503, "{\"message\":\"read: connection reset by peer\"}");
            }
            return switch (method) {
                case "GET" -> read(path, query);
                case "DELETE" -> delete(path);
                case "POST" -> store(path + "/" + JSON.readTree(body).at("/metadata/name").asText(), JSON.readTree(body), "Update");
                case "PUT" -> store(path, JSON.readTree(body), "Update");
                case "PATCH" -> contentType.contains("json-patch")
                        ? store(path, JsonPatch.apply(JSON.readTree(body), objects.get(path)), "Update")
                        : store(path, JSON.readTree(body), "Apply");
                default -> new K8sApiResponse(405, "{}");
            };
        } catch (Exception ex) {
            return new K8sApiResponse(500, "{\"kind\":\"Status\",\"message\":\"fake: " + ex + "\"}");
        }
    }

    private K8sApiResponse store(String path, JsonNode node, String operation) {
        ObjectNode merged = objects.containsKey(path) ? objects.get(path).deepCopy() : JSON.createObjectNode();
        merged.setAll((ObjectNode) node);
        merged.withObjectProperty("metadata").put("uid", UUID.nameUUIDFromBytes(path.getBytes()).toString());
        mark(merged, "fabric8", operation);
        // Like the real one, Longhorn puts its finalizers back for as long as it runs.
        if (path.startsWith("/apis/longhorn.io/") && has("/daemonsets/longhorn-manager")) {
            merged.withObjectProperty("metadata").putArray("finalizers").add("longhorn.io");
        }
        if (path.contains("/customresourcedefinitions/")) {
            merged.withObjectProperty("status").putArray("conditions").addObject().put("type", "Established").put("status", "True");
        }
        objects.put(path, merged);
        return new K8sApiResponse(200, merged.toString());
    }

    private K8sApiResponse delete(String path) {
        ObjectNode found = objects.get(path);
        if (found == null) return notFound();
        if (undeletable.stream().anyMatch(path::endsWith)) return new K8sApiResponse(200, found.toString());
        if (path.startsWith("/api/v1/namespaces/") && path.split("/").length == 5 && objects.entrySet().stream().anyMatch(e ->
                e.getKey().contains("/namespaces/" + path.split("/")[4] + "/") && !e.getValue().at("/metadata/finalizers").isEmpty())) {
            found.withObjectProperty("metadata").put("deletionTimestamp", "2026-12-29T15:00:00Z");
            return new K8sApiResponse(200, found.toString()); // stays "Terminating"
        }
        objects.remove(path);
        // A namespace that was waiting for this object can go now.
        for (String waiting : List.copyOf(objects.keySet())) {
            if (waiting.startsWith("/api/v1/namespaces/") && waiting.split("/").length == 5 && !waiting.equals(path)
                    && path.startsWith(waiting + "/") && objects.get(waiting).at("/metadata").has("deletionTimestamp")) {
                delete(waiting);
            }
        }
        if (path.startsWith("/api/v1/namespaces/") && path.split("/").length == 5) {
            objects.keySet().removeIf(other -> other.contains("/namespaces/" + path.split("/")[4] + "/"));
        }
        if (path.contains("/customresourcedefinitions/")) {
            String group = found.at("/spec/group").asText();
            String plural = found.at("/spec/names/plural").asText();
            objects.keySet().removeIf(other -> other.startsWith("/apis/" + group + "/") && other.contains("/" + plural + "/"));
        }
        return new K8sApiResponse(200, "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Success\"}");
    }

    private K8sApiResponse read(String path, String query) {
        if (objects.containsKey(path)) return new K8sApiResponse(200, objects.get(path).toString());
        String[] parts = path.split("/");
        if (parts[1].equals("apis") && parts.length <= 4) return discovery(parts);

        int base = parts[1].equals("api") ? 3 : 4;
        String prefix = String.join("/", List.of(parts).subList(0, base)) + "/";
        boolean inNamespace = parts.length == base + 3 && parts[base].equals("namespaces");
        if (!inNamespace && parts.length != base + 1) return notFound();
        String plural = parts[parts.length - 1];
        ObjectNode list = JSON.createObjectNode().put("kind", "List").put("apiVersion", "v1");
        ArrayNode items = list.putArray("items");
        objects.forEach((key, value) -> {
            String[] own = key.split("/");
            if (!key.startsWith(prefix) || !own[own.length - 2].equals(plural)) return;
            if (inNamespace && !key.startsWith(prefix + "namespaces/" + parts[base + 1] + "/")) return;
            if (query.contains("labelSelector=")) {
                String[] label = query.replaceAll(".*labelSelector=([^&]*).*", "$1").split("=");
                if (!label[1].equals(value.path("metadata").path("labels").path(label[0]).asText())) return;
            }
            items.add(value);
        });
        return new K8sApiResponse(200, list.toString());
    }

    private K8sApiResponse discovery(String[] parts) {
        String group = parts[2];
        List<ObjectNode> crds = objects.values().stream().filter(o -> group.equals(o.at("/spec/group").asText())).toList();
        if (crds.isEmpty()) return notFound();
        if (parts.length == 3) {
            return new K8sApiResponse(200, """
                    {"kind":"APIGroup","apiVersion":"v1","name":"%s","preferredVersion":{"groupVersion":"%s/v1","version":"v1"}}"""
                    .formatted(group, group));
        }
        ObjectNode list = JSON.createObjectNode().put("kind", "APIResourceList").put("groupVersion", group + "/v1");
        ArrayNode resources = list.putArray("resources");
        crds.forEach(crd -> {
            String plural = crd.at("/spec/names/plural").asText();
            String kind = crd.at("/spec/names/kind").asText();
            resources.addObject().put("name", plural).put("kind", kind).put("namespaced", true);
            resources.addObject().put("name", plural + "/status").put("kind", kind).put("namespaced", true);
        });
        return new K8sApiResponse(200, list.toString());
    }

    private static K8sApiResponse notFound() {
        return new K8sApiResponse(404, "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"status\":\"Failure\",\"reason\":\"NotFound\",\"code\":404}");
    }
}

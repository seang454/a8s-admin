package co.istad.cluster.infrastructure.helm.adapter;

import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * How a client's cluster reaches central Argo CD and Harbor: directly, or through Cloudflare when something between
 * them drops the traffic, such as a firewall or a provider that does not connect two of its own networks.
 *
 * <p>The other end is the tunnel "a8s-bridge" beside central Argo CD. It exists once for all clusters.</p>
 */
@Slf4j
class ClusterBridge {

    static final String NAMESPACE = "a8s-bridge";
    static final String AUTO = "AUTO";
    static final String ON = "ON";
    static final String OFF = "OFF";

    private static final String MANAGED_BY = "app.kubernetes.io/managed-by";
    private static final String BY_A8S = "a8s-cluster";
    private static final String TEST_NAMESPACE = "a8s-system";
    private static final String TEST_POD = "a8s-road-test";
    private static final int ARGOCD_LISTENS = 30843;

    /**
     * @param argoCdHost   what the agent connects to; {@code argoCdBridge} is the tunnel's name for the same
     * @param harborHost   where the images come from; {@code harborBridge} is the tunnel's name for the same
     */
    record Addresses(String argoCdHost, int argoCdPort, String harborHost, String argoCdBridge, String harborBridge) {}

    private final Addresses to;
    private final String cloudflaredImage;
    private final String busyboxImage;
    private final Duration timeout;
    private final Duration poll;

    ClusterBridge(Addresses to, String cloudflaredImage, String busyboxImage, Duration timeout, Duration poll) {
        this.to = to;
        this.cloudflaredImage = cloudflaredImage;
        this.busyboxImage = busyboxImage;
        this.timeout = timeout;
        this.poll = poll;
    }

    /** @return the choice, or null when the text is not one */
    static String choice(String text) {
        if (text == null || text.isBlank()) return AUTO;
        String upper = text.trim().toUpperCase();
        return AUTO.equals(upper) || ON.equals(upper) || OFF.equals(upper) ? upper : null;
    }

    /** Whether this cluster should use the bridge, by its owner's choice or by trying the direct way. */
    boolean isNeeded(KubernetesClient client, String choice) {
        if (isBlank(to.argoCdBridge()) || isBlank(to.harborBridge())) return false;
        if (OFF.equals(choice)) return false;
        if (ON.equals(choice)) return true;
        Boolean open = directWayOpen(client);
        if (open == null) {
            log.warn("Could not test the direct way to Argo CD and Harbor. Keeping the way this cluster uses now.");
            return isInstalled(client);
        }
        return !open;
    }

    /** Tries both ports from inside the cluster. Null when the test itself could not run. */
    private Boolean directWayOpen(KubernetesClient client) {
        var pod = client.pods().inNamespace(TEST_NAMESPACE).withName(TEST_POD);
        try {
            pod.withGracePeriod(0).delete();
            waitFor(() -> pod.get() == null);
            client.pods().inNamespace(TEST_NAMESPACE).resource(Serialization.unmarshal(testPod(), Pod.class)).create();
            String[] found = new String[1];
            waitFor(() -> {
                found[0] = resultOf(pod.get());
                return found[0] != null;
            });
            log.info("Direct way to Argo CD and Harbor: {}", found[0]);
            return found[0] == null ? null : found[0].contains("argocd=open") && found[0].contains("harbor=open");
        } catch (Exception ex) {
            log.warn("Testing the direct way to Argo CD and Harbor failed: {}", ex.getMessage());
            return null;
        } finally {
            try {
                pod.withGracePeriod(0).delete();
            } catch (Exception ignored) {
                // It ends by itself and the next test replaces it.
            }
        }
    }

    private static String resultOf(Pod pod) {
        if (pod == null || pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null) return null;
        return pod.getStatus().getContainerStatuses().stream()
                .map(status -> status.getState() != null ? status.getState().getTerminated() : null)
                .filter(ended -> ended != null && ended.getMessage() != null && ended.getMessage().contains("argocd="))
                .map(ended -> ended.getMessage().trim())
                .findFirst().orElse(null);
    }

    /** @return the address inside the cluster that leads to Argo CD through the bridge */
    String install(KubernetesClient client) {
        var namespace = client.namespaces().withName(NAMESPACE);
        BooleanSupplier usable = () -> namespace.get() == null || namespace.get().getMetadata().getDeletionTimestamp() == null;
        waitFor(usable);
        if (!usable.getAsBoolean()) {
            throw new IllegalStateException("The bridge is still being removed. Try again in a few minutes.");
        }
        client.namespaces().resource(Serialization.unmarshal("""
                apiVersion: v1
                kind: Namespace
                metadata: { name: %s, labels: { %s: %s } }
                """.formatted(NAMESPACE, MANAGED_BY, BY_A8S), Namespace.class)).forceConflicts().serverSideApply();
        client.apps().deployments().inNamespace(NAMESPACE)
                .resource(Serialization.unmarshal(bridge(), Deployment.class)).forceConflicts().serverSideApply();
        client.services().inNamespace(NAMESPACE)
                .resource(Serialization.unmarshal(service(), Service.class)).forceConflicts().serverSideApply();

        var service = client.services().inNamespace(NAMESPACE).withName("bridge");
        waitFor(() -> service.get() != null && !isBlank(service.get().getSpec().getClusterIP()));
        Service created = service.get();
        if (created == null || isBlank(created.getSpec().getClusterIP())) {
            throw new IllegalStateException("The bridge got no address in the cluster.");
        }
        String ip = created.getSpec().getClusterIP();
        client.apps().daemonSets().inNamespace(NAMESPACE)
                .resource(Serialization.unmarshal(machineNames(ip), DaemonSet.class)).forceConflicts().serverSideApply();

        var deployment = client.apps().deployments().inNamespace(NAMESPACE).withName("bridge");
        waitFor(() -> {
            Deployment now = deployment.get();
            return now != null && now.getStatus() != null && now.getStatus().getReadyReplicas() != null
                    && now.getStatus().getReadyReplicas() > 0;
        });
        return ip;
    }

    /**
     * Only what A8S installed; one that somebody set up by hand stays. The empty namespace stays too: with a machine
     * that is down it could not go away, and nobody could turn the bridge on again until that machine is back.
     */
    void remove(KubernetesClient client) {
        if (isInstalled(client)) removeParts(client);
    }

    static void removeParts(KubernetesClient client) {
        client.apps().daemonSets().inNamespace(NAMESPACE).withName("machine-names").delete();
        client.apps().deployments().inNamespace(NAMESPACE).withName("bridge").delete();
        client.services().inNamespace(NAMESPACE).withName("bridge").delete();
        // On a machine that is down a pod never starts, and Kubernetes waits for that machine to confirm its end.
        // Pods that do run must end by themselves, because that takes the name out of /etc/hosts.
        var pods = client.pods().inNamespace(NAMESPACE);
        pods.list().getItems().stream()
                .filter(pod -> pod.getStatus() != null && "Pending".equals(pod.getStatus().getPhase()))
                .forEach(pod -> pods.withName(pod.getMetadata().getName()).withGracePeriod(0).delete());
    }

    private static boolean isInstalled(KubernetesClient client) {
        Deployment bridge = client.apps().deployments().inNamespace(NAMESPACE).withName("bridge").get();
        return bridge != null && bridge.getMetadata().getLabels() != null
                && BY_A8S.equals(bridge.getMetadata().getLabels().get(MANAGED_BY));
    }

    // dnsPolicy Default: the machine's own DNS, so a bridge that is already there cannot make the test pass.
    private String testPod() {
        return """
                apiVersion: v1
                kind: Pod
                metadata: { name: %s, namespace: %s, labels: { %s: %s } }
                spec:
                  restartPolicy: Never
                  dnsPolicy: Default
                  activeDeadlineSeconds: 120
                  automountServiceAccountToken: false
                  containers:
                    - name: test
                      image: %s
                      command:
                        - sh
                        - -c
                        - |
                          try() { for i in 1 2; do nc -z -w 5 "$1" "$2" >/dev/null 2>&1 && { echo open; return; }; done; echo blocked; }
                          echo "argocd=$(try %s %d) harbor=$(try %s 443)" > /dev/termination-log
                      resources: { requests: { cpu: 10m, memory: 16Mi }, limits: { cpu: 100m, memory: 32Mi } }
                """.formatted(TEST_POD, TEST_NAMESPACE, MANAGED_BY, BY_A8S, busyboxImage,
                to.argoCdHost(), to.argoCdPort(), to.harborHost());
    }

    private String bridge() {
        return """
                apiVersion: apps/v1
                kind: Deployment
                metadata: { name: bridge, namespace: %1$s, labels: { app: bridge, %2$s: %3$s } }
                spec:
                  replicas: 2
                  selector: { matchLabels: { app: bridge } }
                  template:
                    metadata: { labels: { app: bridge } }
                    spec:
                      automountServiceAccountToken: false
                      topologySpreadConstraints:
                        - maxSkew: 1
                          topologyKey: kubernetes.io/hostname
                          whenUnsatisfiable: ScheduleAnyway
                          labelSelector: { matchLabels: { app: bridge } }
                      containers:
                        - name: argocd
                          image: %4$s
                          args: [access, tcp, --hostname, %5$s, --url, "0.0.0.0:%7$d"]
                          ports: [{ containerPort: %7$d }]
                          readinessProbe: { tcpSocket: { port: %7$d }, periodSeconds: 10 }
                          resources: { requests: { cpu: 10m, memory: 32Mi }, limits: { memory: 256Mi } }
                        - name: harbor
                          image: %4$s
                          args: [access, tcp, --hostname, %6$s, --url, "0.0.0.0:8443"]
                          ports: [{ containerPort: 8443 }]
                          readinessProbe: { tcpSocket: { port: 8443 }, periodSeconds: 10 }
                          resources: { requests: { cpu: 10m, memory: 32Mi }, limits: { memory: 256Mi } }
                """.formatted(NAMESPACE, MANAGED_BY, BY_A8S, cloudflaredImage, to.argoCdBridge(), to.harborBridge(), ARGOCD_LISTENS);
    }

    private String service() {
        return """
                apiVersion: v1
                kind: Service
                metadata: { name: bridge, namespace: %s, labels: { %s: %s } }
                spec:
                  selector: { app: bridge }
                  ports:
                    - { name: argocd, port: %d, targetPort: %d }
                    - { name: harbor, port: 443, targetPort: 8443 }
                """.formatted(NAMESPACE, MANAGED_BY, BY_A8S, to.argoCdPort(), ARGOCD_LISTENS);
    }

    /**
     * The machines download the images, and they do not use the cluster's DNS. So each one, also one added later, gets
     * Harbor's name in /etc/hosts. The file is written in place, because replacing it would not reach the machine, and
     * the line goes away again together with the pod.
     */
    private String machineNames(String ip) {
        return """
                apiVersion: apps/v1
                kind: DaemonSet
                metadata: { name: machine-names, namespace: %1$s, labels: { app: machine-names, %2$s: %3$s } }
                spec:
                  selector: { matchLabels: { app: machine-names } }
                  updateStrategy: { type: RollingUpdate, rollingUpdate: { maxUnavailable: "100%%" } }
                  template:
                    metadata: { labels: { app: machine-names } }
                    spec:
                      automountServiceAccountToken: false
                      terminationGracePeriodSeconds: 10
                      tolerations: [{ operator: Exists }]
                      containers:
                        - name: machine-names
                          image: %4$s
                          env:
                            - { name: LINE, value: "%5$s %6$s # a8s-bridge" }
                          command:
                            - sh
                            - -c
                            - |
                              others() { grep -v '# a8s-bridge' /node/hosts > /tmp/hosts; [ -s /tmp/hosts ]; }
                              add() { grep -qxF "$LINE" /node/hosts || { others && echo "$LINE" >> /tmp/hosts && cat /tmp/hosts > /node/hosts; }; }
                              trap 'others && cat /tmp/hosts > /node/hosts; exit 0' TERM INT
                              while :; do add; sleep 60 & wait $!; done
                          securityContext: { allowPrivilegeEscalation: false, capabilities: { drop: [ALL] } }
                          resources: { requests: { cpu: 5m, memory: 8Mi }, limits: { memory: 32Mi } }
                          volumeMounts: [{ name: hosts, mountPath: /node/hosts }]
                      volumes: [{ name: hosts, hostPath: { path: /etc/hosts, type: File } }]
                """.formatted(NAMESPACE, MANAGED_BY, BY_A8S, busyboxImage, ip, to.harborHost());
    }

    private void waitFor(BooleanSupplier done) {
        long end = System.nanoTime() + timeout.toNanos();
        while (!done.getAsBoolean() && System.nanoTime() < end) {
            try {
                Thread.sleep(poll.toMillis());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static boolean isBlank(String text) {
        return text == null || text.isBlank();
    }
}

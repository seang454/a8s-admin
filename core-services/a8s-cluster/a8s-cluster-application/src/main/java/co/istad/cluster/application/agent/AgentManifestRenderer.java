package co.istad.cluster.application.agent;

import co.istad.cluster.domain.aggregate.ClusterAggregate;

/**
 * Renders the Kubernetes YAML manifest downloaded by `kubectl apply -f .../install-agent.yaml?token=...`.
 */
public final class AgentManifestRenderer {

    private AgentManifestRenderer() {}

    public static String render(ClusterAggregate cluster, String wsUrl, String agentImage) {
        return render(cluster, wsUrl, agentImage, "", false);
    }

    public static String render(ClusterAggregate cluster, String wsUrl, String agentImage, String grpcTarget, boolean grpcTls) {
        String clusterId = cluster.getId().toString();
        String clusterName = cluster.getName();
        String token = cluster.getAgentToken();
        String ingressDomain = cluster.getDefaultIngressDomain() != null ? cluster.getDefaultIngressDomain() : "seang.shop";
        String safeGrpcTarget = grpcTarget != null ? grpcTarget : "";

        return """
                apiVersion: v1
                kind: Namespace
                metadata:
                  name: a8s-system
                  labels:
                    app.kubernetes.io/part-of: a8s-platform
                ---
                apiVersion: v1
                kind: ServiceAccount
                metadata:
                  name: a8s-agent
                  namespace: a8s-system
                ---
                apiVersion: rbac.authorization.k8s.io/v1
                kind: ClusterRoleBinding
                metadata:
                  name: a8s-agent-cluster-admin
                roleRef:
                  apiGroup: rbac.authorization.k8s.io
                  kind: ClusterRole
                  name: cluster-admin
                subjects:
                  - kind: ServiceAccount
                    name: a8s-agent
                    namespace: a8s-system
                ---
                apiVersion: v1
                kind: Secret
                metadata:
                  name: a8s-agent-credentials
                  namespace: a8s-system
                type: Opaque
                stringData:
                  A8S_AGENT_TOKEN: "%s"
                ---
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: a8s-agent
                  namespace: a8s-system
                  labels:
                    app: a8s-agent
                    app.kubernetes.io/part-of: a8s-platform
                spec:
                  replicas: 1
                  selector:
                    matchLabels:
                      app: a8s-agent
                  template:
                    metadata:
                      labels:
                        app: a8s-agent
                    spec:
                      serviceAccountName: a8s-agent
                      restartPolicy: Always
                      tolerations:
                        - key: node-role.kubernetes.io/control-plane
                          operator: Exists
                          effect: NoSchedule
                        - key: node-role.kubernetes.io/master
                          operator: Exists
                          effect: NoSchedule
                      affinity:
                        nodeAffinity:
                          preferredDuringSchedulingIgnoredDuringExecution:
                            - weight: 100
                              preference:
                                matchExpressions:
                                  - key: kubernetes.io/hostname
                                    operator: In
                                    values:
                                      - master01
                            - weight: 80
                              preference:
                                matchExpressions:
                                  - key: node-role.kubernetes.io/control-plane
                                    operator: Exists
                      containers:
                        - name: a8s-agent
                          image: %s
                          imagePullPolicy: Always
                          env:
                            - name: A8S_WS_URL
                              value: "%s"
                            - name: A8S_GRPC_TARGET
                              value: "%s"
                            - name: A8S_GRPC_TLS
                              value: "%s"
                            - name: A8S_CLUSTER_ID
                              value: "%s"
                            - name: A8S_CLUSTER_NAME
                              value: "%s"
                            - name: A8S_INGRESS_DOMAIN
                              value: "%s"
                            - name: A8S_AGENT_TOKEN
                              valueFrom:
                                secretKeyRef:
                                  name: a8s-agent-credentials
                                  key: A8S_AGENT_TOKEN
                          resources:
                            requests:
                              cpu: 50m
                              memory: 128Mi
                            limits:
                              cpu: 500m
                              memory: 512Mi
                """.formatted(token, agentImage, wsUrl, safeGrpcTarget, String.valueOf(grpcTls), clusterId, clusterName, ingressDomain);
    }
}

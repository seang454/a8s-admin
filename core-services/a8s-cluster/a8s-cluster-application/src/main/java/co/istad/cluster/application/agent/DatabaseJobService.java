package co.istad.cluster.application.agent;

import co.istad.cluster.application.agent.DatabaseJobFactory.Action;
import co.istad.cluster.service.port.output.AgentProxyPort;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.UUID;

/** Backups and restores of single databases, as jobs on the cluster of the database. */
@Service
@RequiredArgsConstructor
public class DatabaseJobService {

    public enum State { RUNNING, SUCCEEDED, FAILED, MISSING, UNREACHABLE }

    /** @param message why it failed, in the words of the database's own tools; empty otherwise */
    public record Status(State state, String message) {}

    /** The message is for the user. */
    public static class JobException extends RuntimeException {
        JobException(String message) {
            super(message);
        }
    }

    private static final int MAX_MESSAGE = 500;

    private final AgentSessionRegistry agents;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public void start(UUID clusterId, String namespace, String pod, boolean restore, String name, String url) {
        if (!agents.isConnected(clusterId)) {
            throw new JobException("The cluster is not connected right now.");
        }
        AgentProxyPort.K8sApiResponse found = call(clusterId, "GET", "/api/v1/namespaces/" + namespace + "/pods/" + pod, null);
        JsonNode database = read(found);
        if (found.statusCode() == 404 || database == null) {
            throw new JobException("The database does not run on the cluster.");
        }
        if (!DatabaseJobFactory.supports(database.path("metadata").path("labels").path("app.kubernetes.io/name").asText())) {
            throw new JobException("A8S cannot back up this type of database yet.");
        }
        AgentProxyPort.K8sApiResponse created = call(clusterId, "POST", jobs(namespace),
                DatabaseJobFactory.job(database, restore ? Action.RESTORE : Action.BACKUP, name));
        JsonNode job = read(created);
        if (created.statusCode() != 201 || job == null) {
            throw new JobException("The cluster refused the job: " + reason(created));
        }
        AgentProxyPort.K8sApiResponse link = call(clusterId, "POST", "/api/v1/namespaces/" + namespace + "/secrets",
                DatabaseJobFactory.link(name, job.path("metadata").path("uid").asText(), url));
        if (link.statusCode() != 201) {
            stop(clusterId, namespace, name);
            throw new JobException("The cluster refused the job: " + reason(link));
        }
    }

    public Status status(UUID clusterId, String namespace, String name) {
        if (!agents.isConnected(clusterId)) {
            return new Status(State.UNREACHABLE, "");
        }
        AgentProxyPort.K8sApiResponse response = call(clusterId, "GET", jobs(namespace) + "/" + name, null);
        if (response.statusCode() == 404) {
            return new Status(State.MISSING, "");
        }
        JsonNode job = read(response);
        if (job == null) {
            return new Status(State.UNREACHABLE, "");
        }
        if (job.path("status").path("succeeded").asInt() > 0) {
            return new Status(State.SUCCEEDED, "");
        }
        for (JsonNode condition : job.path("status").path("conditions")) {
            if ("Failed".equals(condition.path("type").asText()) && "True".equals(condition.path("status").asText())) {
                return new Status(State.FAILED, "DeadlineExceeded".equals(condition.path("reason").asText())
                        ? "It took longer than three hours." : lastWords(clusterId, namespace, name));
            }
        }
        return new Status(State.RUNNING, "");
    }

    public void stop(UUID clusterId, String namespace, String name) {
        call(clusterId, "DELETE", jobs(namespace) + "/" + name + "?propagationPolicy=Background", null);
    }

    private String lastWords(UUID clusterId, String namespace, String name) {
        JsonNode pods = read(call(clusterId, "GET", "/api/v1/namespaces/" + namespace + "/pods?labelSelector=job-name%3D" + name, null));
        if (pods != null) {
            for (JsonNode pod : pods.path("items")) {
                for (String kind : new String[]{"initContainerStatuses", "containerStatuses"}) {
                    for (JsonNode container : pod.path("status").path(kind)) {
                        JsonNode ended = container.path("state").path("terminated");
                        if (ended.path("exitCode").asInt() != 0) {
                            String words = ended.path("message").asText().strip();
                            if (words.isEmpty()) {
                                words = ended.path("reason").asText();
                            }
                            return words.length() > MAX_MESSAGE ? "…" + words.substring(words.length() - MAX_MESSAGE) : words;
                        }
                    }
                }
            }
        }
        return "";
    }

    private static String jobs(String namespace) {
        return "/apis/batch/v1/namespaces/" + namespace + "/jobs";
    }

    private AgentProxyPort.K8sApiResponse call(UUID clusterId, String method, String path, JsonNode body) {
        return agents.sendApiRequest(clusterId, method, path, body == null ? null : body.toString(), "application/json");
    }

    private JsonNode read(AgentProxyPort.K8sApiResponse response) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            return null;
        }
        try {
            return objectMapper.readTree(response.body());
        } catch (IOException ex) {
            return null;
        }
    }

    private String reason(AgentProxyPort.K8sApiResponse response) {
        try {
            return objectMapper.readTree(response.body()).path("message").asText("HTTP " + response.statusCode());
        } catch (IOException | IllegalArgumentException ex) {
            return "HTTP " + response.statusCode();
        }
    }
}

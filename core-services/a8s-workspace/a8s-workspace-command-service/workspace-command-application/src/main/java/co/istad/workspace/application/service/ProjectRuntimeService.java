package co.istad.workspace.application.service;

import co.istad.workspace.domain.aggregate.ProjectAggregate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** What the cluster says about a single-app project. That its build worked does not mean that it runs. */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectRuntimeService {

    /** UNKNOWN: the cluster could not be asked. NONE: nothing is installed. UPDATE_FAILING: only the previous version runs. */
    public enum State { RUNNING, STARTING, CRASHING, UPDATE_FAILING, NONE, UNKNOWN }

    public record Pod(String name, boolean ready, String status, String reason, Integer exitCode, int restarts, String createdAt) {}

    /** @param reason of the newest pod, as Kubernetes names it; empty when there is nothing to explain */
    public record Runtime(State state, String reason, Integer exitCode, int restarts, List<Pod> pods) {}

    private static final Set<String> BROKEN = Set.of("CrashLoopBackOff", "Error", "OOMKilled", "ContainerCannotRun", "RunContainerError",
            "ImagePullBackOff", "ErrImagePull", "InvalidImageName", "CreateContainerConfigError", "CreateContainerError");

    private final ProjectDeploySettingsService settingsService;
    private final RestTemplate restTemplate = createRestTemplate();

    @Value("${cluster.service-url:http://localhost:20260}")
    private String clusterServiceUrl;

    private static RestTemplate createRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(12_000);
        return new RestTemplate(factory);
    }

    public Runtime read(ProjectAggregate project, String namespace, String authHeader) {
        return read(project, fetchPods(namespace, clusterOf(project), authHeader));
    }

    /** The cluster a project was deployed to, because the same namespace can exist in several. Empty when it is not known. */
    public String clusterOf(ProjectAggregate project) {
        try {
            String cluster = settingsService.find(project.getId()).map(ProjectDeploySettings::targetClusterId).orElse(null);
            return cluster == null ? "" : cluster.trim().replaceFirst("^cluster-", "");
        } catch (RuntimeException ex) {
            log.warn("The settings of project {} cannot be read: {}", project.getId(), ex.getMessage());
            return "";
        }
    }

    /** All pods of a namespace; null when the cluster could not be asked. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> fetchPods(String namespace, String clusterId, String authHeader) {
        if (!StringUtils.hasText(namespace)) {
            return null;
        }
        try {
            Map<String, Object> body = get("/api/v1/clusters/namespace-pods", authHeader, "namespace", namespace, "clusterId", clusterId);
            return body != null && Boolean.TRUE.equals(body.get("reachable")) && body.get("pods") instanceof List<?> pods
                    ? (List<Map<String, Object>>) pods : null;
        } catch (RuntimeException ex) {
            log.warn("Could not ask the cluster for the pods of {}: {}", namespace, ex.getMessage());
            return null;
        }
    }

    public Runtime read(ProjectAggregate project, List<Map<String, Object>> namespacePods) {
        if (namespacePods == null) {
            return new Runtime(State.UNKNOWN, "", null, 0, List.of());
        }
        String name = ProjectNames.deployedName(project.getName());
        List<Pod> pods = namespacePods.stream()
                .filter(pod -> pod.get("labels") instanceof Map<?, ?> labels && name.equals(labels.get("platform.devops/project-name")))
                .map(ProjectRuntimeService::toPod)
                .sorted(Comparator.comparing(Pod::createdAt).reversed())
                .toList();
        if (pods.isEmpty()) {
            return new Runtime(State.NONE, "", null, 0, pods);
        }
        Pod newest = pods.getFirst();
        State state;
        if (newest.ready()) {
            state = State.RUNNING;
        } else if (BROKEN.contains(newest.reason()) || newest.restarts() > 1) {
            state = pods.stream().anyMatch(Pod::ready) ? State.UPDATE_FAILING : State.CRASHING;
        } else {
            state = State.STARTING;
        }
        return new Runtime(state, newest.reason(), newest.exitCode(), newest.restarts(), pods);
    }

    private static Pod toPod(Map<String, Object> pod) {
        return new Pod(text(pod.get("name")), Boolean.TRUE.equals(pod.get("ready")), text(pod.get("status")), text(pod.get("reason")),
                pod.get("exitCode") instanceof Number code ? code.intValue() : null,
                pod.get("restarts") instanceof Number restarts ? restarts.intValue() : 0, text(pod.get("creationTimestamp")));
    }

    /** What the app itself writes; the error is empty when that worked. */
    public Map<String, Object> readLog(ProjectAggregate project, String namespace, String podName, int lines, String authHeader) {
        try {
            Map<String, Object> body = get("/api/v1/clusters/pod-logs", authHeader, "namespace", namespace, "podName", podName,
                    "tailLines", String.valueOf(Math.clamp(lines, 10, 2000)), "clusterId", clusterOf(project));
            return Map.of("logs", text(body == null ? null : body.get("logs")), "error", text(body == null ? null : body.get("error")));
        } catch (RuntimeException ex) {
            log.warn("Could not read the log of {}/{}: {}", namespace, podName, ex.getMessage());
            return Map.of("logs", "", "error", "The cluster cannot be reached right now.");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String path, String authHeader, String... parameters) {
        UriComponentsBuilder url = UriComponentsBuilder.fromUriString(clusterServiceUrl.replaceAll("/+$", "") + path);
        List<String> values = new ArrayList<>();
        for (int i = 0; i < parameters.length; i += 2) {
            if (StringUtils.hasText(parameters[i + 1])) {
                url.queryParam(parameters[i], "{" + parameters[i] + "}");
                values.add(parameters[i + 1]);
            }
        }
        URI uri = url.encode().buildAndExpand(values.toArray()).toUri();
        HttpHeaders headers = new HttpHeaders();
        if (StringUtils.hasText(authHeader)) {
            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
        }
        return restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), Map.class).getBody();
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }
}

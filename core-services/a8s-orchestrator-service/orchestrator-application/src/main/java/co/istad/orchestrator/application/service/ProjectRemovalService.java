package co.istad.orchestrator.application.service;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.orchestrator.service.port.output.MonolithGitOpsPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Removes apps from Git at once, and knows of every deleted project whether its app still runs. The project itself is
 * already gone by then. Removals live in memory: after a restart the app still goes, but nobody sees it going.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ProjectRemovalService {

    static final Duration SLOW = Duration.ofMinutes(15);
    static final Duration FORGET = Duration.ofHours(2);

    private final MonolithGitOpsPort gitOps;
    private final WorkspaceOwnershipGuard workspaces;

    @Value("${cluster.service-url:http://localhost:20260}")
    private String clusterServiceUrl = "http://localhost:20260";

    private final RestTemplate restTemplate = createRestTemplate();
    private final Map<UUID, Removal> removals = new ConcurrentHashMap<>();

    public enum State { WAITING, REMOVING, FAILED }

    /** @param message why it takes long or failed; null when all goes well */
    public record View(UUID projectId, String projectName, State state, String message, Instant startedAt) {}

    /** @param appName null when nobody can tell which pods belong to the project */
    record Removal(UUID projectId, String projectName, String namespace, String cluster, String appName, Instant startedAt,
                   boolean outOfGit, String problem) {

        Removal removedFromGit() {
            return new Removal(projectId, projectName, namespace, cluster, appName, startedAt, true, null);
        }

        Removal failed(String reason) {
            return new Removal(projectId, projectName, namespace, cluster, appName, startedAt, false, reason);
        }
    }

    /** @return whether the app is out of Git now; if not, Jenkins still has to do that */
    public boolean removeMonolith(UUID projectId, String userId, String namespace, String projectName, String cluster) {
        boolean outOfGit = false;
        try {
            MonolithGitOpsPort.Result result = gitOps.remove(namespace, userId, projectName);
            outOfGit = result != MonolithGitOpsPort.Result.NOT_CONFIGURED;
            if (!outOfGit) {
                log.warn("GITOPS_GITHUB_TOKEN is not set, so removing '{}' waits until Jenkins is free", projectName);
            }
        } catch (RuntimeException ex) {
            log.error("Could not remove '{}' from Git, Jenkins has to do it: {}", projectName, ex.getMessage());
        }
        String appName = StringUtils.hasText(userId) && StringUtils.hasText(projectName) ? gitOps.appName(userId, projectName) : null;
        track(new Removal(projectId, projectName, namespace, cluster, appName, Instant.now(), outOfGit, null));
        return outOfGit;
    }

    /** Jenkins removes these, because their files are in another repository. */
    public void removeMicroservices(UUID projectId, String namespace, String projectName, String cluster) {
        track(new Removal(projectId, projectName, namespace, cluster, null, Instant.now(), false, null));
    }

    void track(Removal removal) {
        if (removal.projectId() != null) {
            removals.put(removal.projectId(), removal);
        }
    }

    /** @param problem null when Jenkins finished its part */
    public void cleanupEnded(UUID projectId, String problem) {
        if (projectId != null) {
            removals.computeIfPresent(projectId, (id, removal) -> problem == null ? removal.removedFromGit()
                    : removal.outOfGit() ? removal : removal.failed(problem));
        }
    }

    public void forget(UUID projectId) {
        if (projectId != null) {
            removals.remove(projectId);
        }
    }

    /** The pods of a new app with the same name are not those of the deleted one. */
    public void deployed(String namespace, String userId, String projectName) {
        if (StringUtils.hasText(namespace) && StringUtils.hasText(userId) && StringUtils.hasText(projectName)) {
            String appName = gitOps.appName(userId, projectName);
            removals.values().removeIf(removal -> namespace.equals(removal.namespace()) && appName.equals(removal.appName()));
        }
    }

    /** What is not listed any more is gone. */
    public List<View> list(Authentication caller, String authHeader) {
        removals.values().removeIf(removal -> removal.startedAt().isBefore(Instant.now().minus(FORGET)));
        Map<String, Optional<List<?>>> pods = new HashMap<>();
        List<View> views = new ArrayList<>();
        for (Removal removal : removals.values()) {
            if (!StringUtils.hasText(removal.namespace()) || !workspaces.canAccessNamespace(removal.namespace(), caller)) {
                continue;
            }
            View view = look(removal, pods, authHeader);
            if (view == null) {
                removals.remove(removal.projectId(), removal);
            } else {
                views.add(view);
            }
        }
        views.sort(Comparator.comparing(View::startedAt));
        return views;
    }

    private View look(Removal removal, Map<String, Optional<List<?>>> known, String authHeader) {
        if (removal.problem() != null) {
            return view(removal, State.FAILED, removal.problem());
        }
        if (!removal.outOfGit()) {
            return view(removal, State.WAITING, "Waiting for a free place in Jenkins.");
        }
        if (removal.appName() == null) {
            return null;
        }
        Optional<List<?>> pods = known.computeIfAbsent(removal.cluster() + "/" + removal.namespace(), key -> fetchPods(removal, authHeader));
        if (pods.isPresent() && pods.get().stream().noneMatch(pod -> belongsTo(pod, removal.appName()))) {
            return null;
        }
        boolean slow = removal.startedAt().isBefore(Instant.now().minus(SLOW));
        if (pods.isEmpty()) {
            return view(removal, slow ? State.FAILED : State.REMOVING, "The cluster does not answer, so A8S cannot see whether the app is gone.");
        }
        return slow ? view(removal, State.FAILED, "The app still runs, although it was removed. Check Argo CD of this cluster.")
                : view(removal, State.REMOVING, null);
    }

    private static View view(Removal removal, State state, String message) {
        return new View(removal.projectId(), removal.projectName(), state, message, removal.startedAt());
    }

    private static boolean belongsTo(Object pod, String appName) {
        return pod instanceof Map<?, ?> fields && fields.get("labels") instanceof Map<?, ?> labels
                && appName.equals(labels.get("app.kubernetes.io/instance"));
    }

    /** With the rights of the caller; empty when the cluster did not answer. */
    private Optional<List<?>> fetchPods(Removal removal, String authHeader) {
        try {
            UriComponentsBuilder uri = UriComponentsBuilder.fromUriString(clusterServiceUrl.replaceAll("/+$", "") + "/api/v1/clusters/namespace-pods")
                    .queryParam("namespace", "{namespace}");
            List<Object> values = new ArrayList<>(List.of(removal.namespace()));
            if (StringUtils.hasText(removal.cluster())) {
                uri.queryParam("clusterId", "{clusterId}");
                values.add(removal.cluster().replaceFirst("^cluster-", ""));
            }
            HttpHeaders headers = new HttpHeaders();
            if (StringUtils.hasText(authHeader)) {
                headers.set(HttpHeaders.AUTHORIZATION, authHeader);
            }
            Map<?, ?> body = restTemplate.exchange(uri.encode().buildAndExpand(values.toArray()).toUri(), HttpMethod.GET,
                    new HttpEntity<>(headers), Map.class).getBody();
            return body != null && Boolean.TRUE.equals(body.get("reachable")) && body.get("pods") instanceof List<?> pods
                    ? Optional.of(pods) : Optional.empty();
        } catch (RuntimeException ex) {
            log.warn("Could not ask the cluster for the pods of {}: {}", removal.namespace(), ex.getMessage());
            return Optional.empty();
        }
    }

    private static RestTemplate createRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(15_000);
        return new RestTemplate(factory);
    }
}

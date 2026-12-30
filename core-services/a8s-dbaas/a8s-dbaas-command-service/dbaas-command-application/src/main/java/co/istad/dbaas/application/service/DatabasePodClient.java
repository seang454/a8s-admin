package co.istad.dbaas.application.service;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Works on the pods of a database through the cluster service, which holds the connection to every cluster. */
@Service
@Slf4j
public class DatabasePodClient {

    private static final int MAX_REASON = 1000;

    private final RestTemplate restTemplate;

    @Value("${cluster.service-url:http://localhost:20260}")
    private String clusterServiceUrl = "http://localhost:20260";

    public DatabasePodClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(30_000); // the cluster service gives a command 25 seconds
        restTemplate = new RestTemplate(factory);
    }

    /** Size and use of every database pod of a namespace; null when the cluster could not be asked. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> usage(String targetClusterName, String namespace, String authHeader) {
        try {
            URI uri = UriComponentsBuilder.fromUriString(url("/usage"))
                    .queryParam("clusterId", "{clusterId}").queryParam("namespace", "{namespace}")
                    .encode().buildAndExpand(idOf(targetClusterName), namespace).toUri();
            Map<String, Object> body = restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers(authHeader)), Map.class).getBody();
            return body != null && Boolean.TRUE.equals(body.get("reachable")) && body.get("pods") instanceof List<?> pods
                    ? (List<Map<String, Object>>) pods : null;
        } catch (RuntimeException ex) {
            log.warn("Could not ask the cluster for the use of {}: {}", namespace, ex.getMessage());
            return null;
        }
    }

    /** The last lines of one database pod, each after its time; empty when there are none yet. */
    public String logs(String targetClusterName, String namespace, String pod, int lines, String authHeader) {
        try {
            URI uri = UriComponentsBuilder.fromUriString(url("/logs"))
                    .queryParam("clusterId", "{clusterId}").queryParam("namespace", "{namespace}")
                    .queryParam("pod", "{pod}").queryParam("lines", "{lines}")
                    .encode().buildAndExpand(idOf(targetClusterName), namespace, pod, lines).toUri();
            Map<?, ?> body = restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers(authHeader)), Map.class).getBody();
            return body != null && body.get("log") instanceof String log ? log : "";
        } catch (RuntimeException ex) {
            log.warn("Could not read the log of pod {}/{}: {}", namespace, pod, ex.getMessage());
            return "";
        }
    }

    /**
     * @return what the script wrote
     * @throws DatabaseCommandException when the script did not succeed, with its own words
     */
    public String run(String targetClusterName, String namespace, String pod, String container, String script, String authHeader) {
        Map<?, ?> result = post("/run", Map.of("clusterId", idOf(targetClusterName), "namespace", namespace, "pod", pod,
                "container", container, "script", script), authHeader);
        if (result == null) {
            throw new DatabaseCommandException("The cluster gave no answer.");
        }
        if (result.get("error") instanceof String error) {
            throw new DatabaseCommandException(error);
        }
        if (!(result.get("exitCode") instanceof Number exitCode) || exitCode.intValue() != 0) {
            String output = String.valueOf(result.get("output")).strip();
            throw new DatabaseCommandException(output.length() > MAX_REASON ? output.substring(0, MAX_REASON) + "…" : output);
        }
        return String.valueOf(result.get("output"));
    }

    public void restart(String targetClusterName, String namespace, String pod, String authHeader) {
        post("/restart", Map.of("clusterId", idOf(targetClusterName), "namespace", namespace, "pod", pod), authHeader);
    }

    /**
     * The disks of a database that is or was on the cluster, deleted when asked to; null when the cluster gave no answer.
     *
     * @param engine only for a database cluster
     */
    public List<?> disks(boolean delete, String targetClusterName, String namespace, String release, String engine, String authHeader) {
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("clusterId", idOf(targetClusterName));
        database.put("namespace", namespace);
        database.put("release", release);
        database.put("engine", engine);
        try {
            Map<?, ?> body = restTemplate.postForObject(
                    url(delete ? "/disks/delete" : "/disks"), new HttpEntity<>(database, headers(authHeader)), Map.class);
            return body != null && Boolean.TRUE.equals(body.get("reachable")) && body.get("names") instanceof List<?> names ? names : null;
        } catch (RuntimeException ex) {
            log.warn("Could not {} the disks of {}/{}: {}", delete ? "delete" : "find", namespace, release, ex.getMessage());
            return null;
        }
    }

    private Map<?, ?> post(String path, Map<String, Object> body, String authHeader) {
        try {
            return restTemplate.postForObject(url(path), new HttpEntity<>(body, headers(authHeader)), Map.class);
        } catch (RuntimeException ex) {
            // never the body: it may hold a password
            log.warn("The cluster service could not {} pod {}/{}: {}", path, body.get("namespace"), body.get("pod"), ex.getMessage());
            throw new DatabaseCommandException("The cluster cannot be reached right now. Please try again.");
        }
    }

    private String url(String path) {
        return clusterServiceUrl.replaceAll("/+$", "") + "/api/v1/clusters/database-pods" + path;
    }

    private static String idOf(String targetClusterName) {
        return targetClusterName.replaceFirst("^cluster-", "");
    }

    private static HttpHeaders headers(String authHeader) {
        HttpHeaders headers = new HttpHeaders();
        if (StringUtils.hasText(authHeader)) {
            headers.set(HttpHeaders.AUTHORIZATION, authHeader);
        }
        return headers;
    }
}

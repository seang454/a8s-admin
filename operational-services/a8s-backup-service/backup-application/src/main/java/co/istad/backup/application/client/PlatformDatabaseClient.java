package co.istad.backup.application.client;

import co.istad.backup.domain.DatabaseTarget;
import co.istad.backup.service.BackupException;
import co.istad.backup.service.BackupException.Reason;
import co.istad.backup.service.port.DatabasePort;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** Asks the database service what a database is, and the cluster service to run jobs next to it. */
@Component
@Slf4j
public class PlatformDatabaseClient implements DatabasePort {

    private static final String PERMIT = "X-A8S-Backup-Permit";

    private final RestTemplate http;
    private final String databaseService;
    private final String clusterService;

    public PlatformDatabaseClient(
            @Value("${a8s.dbaas.service-url:http://localhost:20263}") String databaseService,
            @Value("${cluster.service-url:http://localhost:20260}") String clusterService
    ) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(30_000);
        this.http = new RestTemplate(factory);
        this.databaseService = databaseService.replaceAll("/+$", "");
        this.clusterService = clusterService.replaceAll("/+$", "") + "/api/v1/clusters/database-backups";
    }

    @Override
    public DatabaseTarget find(UUID databaseId, String authorization) {
        Map<?, ?> found = send(HttpMethod.GET, URI.create(databaseService + "/api/v1/databases/" + databaseId),
                HttpHeaders.AUTHORIZATION, authorization, null);
        if (found == null || !(found.get("targetClusterName") instanceof String cluster)
                || !(found.get("namespace") instanceof String namespace) || !(found.get("releaseName") instanceof String release)) {
            throw new BackupException(Reason.CONFLICT, "A8S does not know where this database runs.");
        }
        return new DatabaseTarget(databaseId, UUID.fromString(String.valueOf(found.get("workspaceId"))),
                String.valueOf(found.get("name")), String.valueOf(found.get("engine")).toUpperCase(Locale.ROOT),
                UUID.fromString(cluster.replaceFirst("^cluster-", "")), namespace, release + "-0", null);
    }

    @Override
    public String askPermit(DatabaseTarget target, String authorization) {
        Map<?, ?> answer = send(HttpMethod.POST, URI.create(clusterService + "/permit"), HttpHeaders.AUTHORIZATION, authorization, place(target));
        return String.valueOf(answer == null ? "" : answer.get("permit"));
    }

    @Override
    public void startJob(DatabaseTarget target, String name, boolean restore, String link) {
        send(HttpMethod.POST, URI.create(clusterService + "/jobs"), PERMIT, target.permit(),
                Map.of("database", place(target), "name", name, "restore", restore, "url", link));
    }

    @Override
    public JobStatus status(DatabaseTarget target, String name) {
        Map<?, ?> answer = send(HttpMethod.GET, job(target, name), PERMIT, target.permit(), null);
        return new JobStatus(JobState.valueOf(String.valueOf(answer.get("state"))), String.valueOf(answer.get("message")));
    }

    @Override
    public void stopJob(DatabaseTarget target, String name) {
        send(HttpMethod.DELETE, job(target, name), PERMIT, target.permit(), null);
    }

    private static Map<String, Object> place(DatabaseTarget target) {
        return Map.of("clusterId", target.clusterId(), "namespace", target.namespace(), "pod", target.pod());
    }

    private URI job(DatabaseTarget target, String name) {
        return UriComponentsBuilder.fromUriString(clusterService + "/jobs/" + name)
                .queryParam("clusterId", target.clusterId()).queryParam("namespace", target.namespace()).queryParam("pod", target.pod())
                .build().toUri();
    }

    private Map<?, ?> send(HttpMethod method, URI uri, String header, String value, Object body) {
        HttpHeaders headers = new HttpHeaders();
        if (value != null) {
            headers.set(header, value);
        }
        try {
            return http.exchange(uri, method, new HttpEntity<>(body, headers), Map.class).getBody();
        } catch (HttpStatusCodeException ex) {
            // never the body: it may hold a link to a file
            log.warn("{} {} answered {}", method, uri.getPath(), ex.getStatusCode());
            throw switch (ex.getStatusCode().value()) {
                case 401, 403 -> new BackupException(Reason.FORBIDDEN, "You do not have access to this database.");
                case 404 -> new BackupException(Reason.NOT_FOUND, "This database was not found.");
                case 409 -> new BackupException(Reason.CONFLICT, messageOf(ex));
                default -> unavailable();
            };
        } catch (RestClientException ex) {
            log.warn("{} {} could not be reached: {}", method, uri.getPath(), ex.getMessage());
            throw unavailable();
        }
    }

    private static String messageOf(HttpStatusCodeException ex) {
        try {
            return new ObjectMapper().readTree(ex.getResponseBodyAsString()).path("message").asText("The cluster refused the job.");
        } catch (IOException unreadable) {
            return "The cluster refused the job.";
        }
    }

    private static BackupException unavailable() {
        return new BackupException(Reason.UNAVAILABLE, "A8S cannot reach the database right now. Please try again.");
    }
}

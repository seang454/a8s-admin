package co.istad.dbaas.application.rest;

import co.istad.a8scommonsecurity.util.WorkspaceOwnershipGuard;
import co.istad.dbaas.application.service.DatabaseCommandException;
import co.istad.dbaas.application.service.DatabasePodClient;
import co.istad.dbaas.application.service.DatabaseRuntimeService;
import co.istad.dbaas.application.service.console.DatabaseConsoleService;
import co.istad.dbaas.application.service.console.DatabaseConsoleService.Caller;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Change;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.NewPassword;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Ref;
import co.istad.dbaas.service.port.input.ChangeDatabaseUseCase.Size;
import co.istad.dbaas.service.port.input.GetDatabaseDeploymentUseCase;
import co.istad.dbaas.service.port.input.GitOpsDbClusterUseCase;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/** Changes and measures databases that already run, single ones and clusters. */
@RestController
@RequiredArgsConstructor
@Slf4j
public class DatabaseOperationsController {

    private static final String SINGLE = "/api/v1/databases/{id}";
    /** The address the frontend uses for changes. Reading goes to the query service there. */
    private static final String SINGLE_ALIAS = "/api/v1/database-deployments/{id}";
    private static final String CLUSTER = "/api/v1/cluster/namespaces/{namespace}/clusters/{clusterId}";

    private static final int LOG_LINES = 200;

    private static final Map<String, Object> APPLIED_SOON =
            Map.of("status", "UPDATING", "message", "Saved. The cluster applies it within a few minutes and restarts the database.");

    private final ChangeDatabaseUseCase changes;
    private final GetDatabaseDeploymentUseCase databases;
    private final GitOpsDbClusterUseCase gitOps;
    private final WorkspaceOwnershipGuard workspaces;
    private final DatabaseRuntimeService runtime;
    private final DatabasePodClient pods;
    private final DatabaseConsoleService console;

    public record EditRequest(String sizeProfile, Boolean networkPolicyEnabled) {}

    public record VersionRequest(@NotBlank String version) {}

    public record PasswordRequest(String password) {}

    public record SettingsRequest(String alias, String operatorNote, Boolean maintenanceMode, Boolean protectFromDelete) {
        Map<String, Object> toMap() {
            if (alias != null && alias.length() > 100 || operatorNote != null && operatorNote.length() > 2000) {
                throw new IllegalArgumentException("The name can have 100 characters and the note 2000.");
            }
            Map<String, Object> settings = new LinkedHashMap<>();
            settings.put("alias", alias);
            settings.put("operatorNote", operatorNote);
            settings.put("maintenanceMode", maintenanceMode);
            settings.put("protectFromDelete", protectFromDelete);
            return settings;
        }
    }

    public record QueryRequest(String query) {}

    public record ClusterEditRequest(String sizeProfile, Size size, Integer instances) {}

    @PatchMapping({SINGLE, SINGLE_ALIAS})
    public ResponseEntity<?> edit(@PathVariable UUID id, @RequestBody EditRequest request, Authentication user) {
        requireOwner(id, user);
        changes.change(Ref.single(id.toString()),
                new Change(profileOf(request.sizeProfile()), null, null, request.networkPolicyEnabled(), null));
        return ResponseEntity.accepted().body(APPLIED_SOON);
    }

    @PostMapping({SINGLE + "/upgrade-version", SINGLE_ALIAS + "/upgrade-version"})
    public ResponseEntity<?> upgrade(@PathVariable UUID id, @Valid @RequestBody VersionRequest request, Authentication user) {
        requireOwner(id, user);
        changes.change(Ref.single(id.toString()), new Change(null, null, null, null, request.version().trim()));
        return ResponseEntity.accepted().body(APPLIED_SOON);
    }

    @PostMapping({SINGLE + "/rotate-password", SINGLE_ALIAS + "/rotate-password"})
    public ResponseEntity<?> changePassword(
            @PathVariable UUID id,
            @RequestBody(required = false) PasswordRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication user
    ) {
        requireOwner(id, user);
        NewPassword changed = changes.changePassword(Ref.single(id.toString()), requested(request), (database, container, script) ->
                pods.run(text(database, "targetClusterName"), text(database, "namespace"),
                        requireRunningPod(database, authHeader), container, script, authHeader));
        return ResponseEntity.ok(passwordAnswer(id.toString(), changed, "The new password works now. The old one no longer does."));
    }

    @PostMapping({SINGLE + "/restart", SINGLE_ALIAS + "/restart"})
    public ResponseEntity<?> restart(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication user
    ) {
        requireOwner(id, user);
        Map<String, Object> database = requireSingle(id);
        pods.restart(text(database, "targetClusterName"), text(database, "namespace"), findPod(database, authHeader), authHeader);
        return ResponseEntity.accepted().body(Map.of("status", "RESTARTING", "message", "The database is restarting."));
    }

    @PatchMapping({SINGLE + "/settings", SINGLE_ALIAS + "/settings"})
    public ResponseEntity<?> saveSettings(@PathVariable UUID id, @RequestBody SettingsRequest request, Authentication user) {
        requireOwner(id, user);
        changes.saveSettings(Ref.single(id.toString()), request.toMap());
        return ResponseEntity.ok(Map.of("message", "Saved."));
    }

    @GetMapping(SINGLE + "/metrics")
    public ResponseEntity<?> getMetrics(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication user
    ) {
        requireOwner(id, user);
        Map<String, Object> database = requireSingle(id);
        List<Map<String, Object>> found = usageOf(database, authHeader);
        Map<String, Object> pod = runtime.findPod(database, found);
        return ResponseEntity.ok(Map.of("servers", pod == null ? List.of() : List.of(shown(pod))));
    }

    @GetMapping(SINGLE + "/logs")
    public ResponseEntity<?> getLogs(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication user
    ) {
        requireOwner(id, user);
        Map<String, Object> database = requireSingle(id);
        Map<String, Object> pod = runtime.findPod(database, podsOf(database, authHeader));
        return ResponseEntity.ok(Map.of("servers", logsOf(database, pod == null ? List.of() : List.of(pod), authHeader)));
    }

    /** Who to log in as. The password is known only to its owner. */
    @GetMapping(SINGLE + "/credentials")
    public ResponseEntity<?> getLogin(@PathVariable UUID id, Authentication user) {
        requireOwner(id, user);
        return ResponseEntity.ok(loginShown(requireSingle(id)));
    }

    private static Map<String, Object> loginShown(Map<String, Object> database) {
        Map<String, Object> login = new LinkedHashMap<>();
        for (String key : List.of("releaseName", "namespace", "engine", "databaseName", "username", "serviceHost", "servicePort")) {
            login.put(key, database.get(key));
        }
        login.put("engine", text(database, "engine").toLowerCase(Locale.ROOT));
        login.put("password", null);
        return login;
    }

    @PostMapping({SINGLE + "/console/test", SINGLE_ALIAS + "/console/test"})
    public ResponseEntity<?> testConsole(@PathVariable UUID id, @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                         Authentication user) {
        return ResponseEntity.ok(console.test(caller(id, authHeader, user)));
    }

    @GetMapping(SINGLE + "/console/namespaces")
    public ResponseEntity<?> getNamespaces(@PathVariable UUID id, @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                           Authentication user) {
        return ResponseEntity.ok(console.namespaces(caller(id, authHeader, user)));
    }

    @GetMapping(SINGLE + "/console/objects")
    public ResponseEntity<?> getObjects(@PathVariable UUID id, @RequestParam(required = false) String namespace,
                                        @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                        Authentication user) {
        return ResponseEntity.ok(console.objects(caller(id, authHeader, user), namespace));
    }

    @GetMapping(SINGLE + "/console/data")
    public ResponseEntity<?> getData(@PathVariable UUID id, @RequestParam(required = false) String namespace, @RequestParam String objectName,
                                     @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer pageSize,
                                     @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                     Authentication user) {
        return ResponseEntity.ok(console.data(caller(id, authHeader, user), namespace, objectName, cursor, pageSize));
    }

    @PostMapping({SINGLE + "/console/query", SINGLE_ALIAS + "/console/query"})
    public ResponseEntity<?> runQuery(@PathVariable UUID id, @RequestBody QueryRequest request,
                                      @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                      Authentication user) {
        return ResponseEntity.ok(console.query(caller(id, authHeader, user), request.query()));
    }

    private Caller caller(UUID id, String authHeader, Authentication user) {
        requireOwner(id, user);
        return new Caller(id.toString(), requireSingle(id), authHeader);
    }

    /** What the console page shows about a cluster. */
    @GetMapping(CLUSTER + "/console/deployment")
    public ResponseEntity<?> getClusterForConsole(@PathVariable String namespace, @PathVariable String clusterId,
                                                  @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                                  Authentication user) {
        Map<String, Object> cluster = clusterCaller(namespace, clusterId, authHeader, user).database();
        DatabaseRuntimeService.ClusterRuntime state = runtime.readCluster(cluster,
                runtime.fetchPods(text(cluster, "namespace"), text(cluster, "targetClusterName"), authHeader), Instant.now());
        Map<String, Object> shown = loginShown(cluster);
        shown.remove("password");
        shown.put("id", clusterId);
        shown.put("projectName", cluster.getOrDefault("name", clusterId));
        shown.put("deploymentMode", "cluster");
        shown.put("version", cluster.get("version"));
        shown.put("createdAt", cluster.get("createdAt"));
        shown.put("status", state.runtime().state().name());
        shown.put("statusMessage", state.runtime().message());
        return ResponseEntity.ok(shown);
    }

    @GetMapping(CLUSTER + "/console/credentials")
    public ResponseEntity<?> getClusterLogin(@PathVariable String namespace, @PathVariable String clusterId, Authentication user) {
        return ResponseEntity.ok(loginShown(clusterCaller(namespace, clusterId, null, user).database()));
    }

    @PostMapping(CLUSTER + "/console/test")
    public ResponseEntity<?> testClusterConsole(@PathVariable String namespace, @PathVariable String clusterId,
                                                @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                                Authentication user) {
        return ResponseEntity.ok(console.test(clusterCaller(namespace, clusterId, authHeader, user)));
    }

    @GetMapping(CLUSTER + "/console/namespaces")
    public ResponseEntity<?> getClusterNamespaces(@PathVariable String namespace, @PathVariable String clusterId,
                                                  @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                                  Authentication user) {
        return ResponseEntity.ok(console.namespaces(clusterCaller(namespace, clusterId, authHeader, user)));
    }

    /** @param scope the schema or database inside; the address already holds the namespace of the cluster */
    @GetMapping(CLUSTER + "/console/objects")
    public ResponseEntity<?> getClusterObjects(@PathVariable String namespace, @PathVariable String clusterId,
                                               @RequestParam(value = "namespace", required = false) String scope,
                                               @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                               Authentication user) {
        return ResponseEntity.ok(console.objects(clusterCaller(namespace, clusterId, authHeader, user), scope));
    }

    @GetMapping(CLUSTER + "/console/data")
    public ResponseEntity<?> getClusterData(@PathVariable String namespace, @PathVariable String clusterId,
                                            @RequestParam(value = "namespace", required = false) String scope, @RequestParam String objectName,
                                            @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer pageSize,
                                            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                            Authentication user) {
        return ResponseEntity.ok(console.data(clusterCaller(namespace, clusterId, authHeader, user), scope, objectName, cursor, pageSize));
    }

    @PostMapping(CLUSTER + "/console/query")
    public ResponseEntity<?> runClusterQuery(@PathVariable String namespace, @PathVariable String clusterId, @RequestBody QueryRequest request,
                                             @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
                                             Authentication user) {
        return ResponseEntity.ok(console.query(clusterCaller(namespace, clusterId, authHeader, user), request.query()));
    }

    private Caller clusterCaller(String namespace, String clusterId, String authHeader, Authentication user) {
        requireNamespace(namespace, user);
        return new Caller(Ref.cluster(namespace, clusterId), gitOps.getCluster(namespace, clusterId).orElseThrow(), authHeader);
    }

    @GetMapping(CLUSTER + "/logs")
    public ResponseEntity<?> getClusterLogs(
            @PathVariable String namespace,
            @PathVariable String clusterId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication user
    ) {
        requireNamespace(namespace, user);
        Map<String, Object> cluster = gitOps.getCluster(namespace, clusterId).orElseThrow();
        return ResponseEntity.ok(Map.of("servers",
                logsOf(cluster, runtime.findServers(cluster, podsOf(cluster, authHeader)), authHeader)));
    }

    private List<Map<String, Object>> logsOf(Map<String, Object> database, List<Map<String, Object>> found, String authHeader) {
        return found.stream().map(pod -> Map.<String, Object>of("name", text(pod, "name"), "log", pods.logs(
                text(database, "targetClusterName"), text(database, "namespace"), text(pod, "name"), LOG_LINES, authHeader))).toList();
    }

    private List<Map<String, Object>> podsOf(Map<String, Object> database, String authHeader) {
        List<Map<String, Object>> found = runtime.fetchPods(text(database, "namespace"), text(database, "targetClusterName"), authHeader);
        if (found == null) {
            throw new DatabaseCommandException("The cluster cannot be reached right now. Please try again.");
        }
        return found;
    }

    @PatchMapping(CLUSTER)
    public ResponseEntity<?> editCluster(
            @PathVariable String namespace, @PathVariable String clusterId, @RequestBody ClusterEditRequest request, Authentication user
    ) {
        requireNamespace(namespace, user);
        changes.change(Ref.cluster(namespace, clusterId), new Change(profileOf(request.sizeProfile()), request.size(), request.instances(), null, null));
        return ResponseEntity.accepted().body(APPLIED_SOON);
    }

    @PostMapping(CLUSTER + "/rotate-password")
    public ResponseEntity<?> changeClusterPassword(
            @PathVariable String namespace,
            @PathVariable String clusterId,
            @RequestBody(required = false) PasswordRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication user
    ) {
        requireNamespace(namespace, user);
        requireCompleteCluster(gitOps.getCluster(namespace, clusterId).orElseThrow(), authHeader);
        NewPassword changed = changes.changePassword(Ref.cluster(namespace, clusterId), requested(request), (database, container, script) -> {
            throw new IllegalStateException("The operator changes the password of a cluster.");
        });
        return ResponseEntity.ok(passwordAnswer(clusterId, changed,
                "Saved. The new password works within a few minutes. Until then, use the old one."));
    }

    @PatchMapping(CLUSTER + "/settings")
    public ResponseEntity<?> saveClusterSettings(
            @PathVariable String namespace, @PathVariable String clusterId, @RequestBody SettingsRequest request, Authentication user
    ) {
        requireNamespace(namespace, user);
        changes.saveSettings(Ref.cluster(namespace, clusterId), request.toMap());
        return ResponseEntity.ok(Map.of("message", "Saved."));
    }

    @GetMapping(CLUSTER + "/metrics")
    public ResponseEntity<?> getClusterMetrics(
            @PathVariable String namespace,
            @PathVariable String clusterId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication user
    ) {
        requireNamespace(namespace, user);
        Map<String, Object> cluster = gitOps.getCluster(namespace, clusterId).orElseThrow();
        return ResponseEntity.ok(Map.of("servers",
                runtime.findServers(cluster, usageOf(cluster, authHeader)).stream().map(DatabaseOperationsController::shown).toList()));
    }

    /** Without the labels, which are of no use outside. */
    private static Map<String, Object> shown(Map<String, Object> pod) {
        Map<String, Object> server = new LinkedHashMap<>(pod);
        server.remove("labels");
        server.remove("creationTimestamp");
        return server;
    }

    private List<Map<String, Object>> usageOf(Map<String, Object> database, String authHeader) {
        List<Map<String, Object>> found = pods.usage(text(database, "targetClusterName"), text(database, "namespace"), authHeader);
        if (found == null) {
            throw new DatabaseCommandException("The cluster cannot be reached right now, so its use is not known.");
        }
        return found;
    }

    private String findPod(Map<String, Object> database, String authHeader) {
        Map<String, Object> pod = runtime.findPod(database, podsOf(database, authHeader));
        if (pod == null) {
            throw new DatabaseCommandException("The database does not run on the cluster.");
        }
        return text(pod, "name");
    }

    private String requireRunningPod(Map<String, Object> database, String authHeader) {
        List<Map<String, Object>> found = runtime.fetchPods(text(database, "namespace"), text(database, "targetClusterName"), authHeader);
        Map<String, Object> pod = found == null ? null : runtime.findPod(database, found);
        if (pod == null || !Boolean.TRUE.equals(pod.get("ready"))) {
            throw new DatabaseCommandException("The database must be running to change its password.");
        }
        return text(pod, "name");
    }

    /** The operators of MySQL and MongoDB change a password only while every server runs. */
    private void requireCompleteCluster(Map<String, Object> cluster, String authHeader) {
        DatabaseRuntimeService.ClusterRuntime state = runtime.readCluster(cluster,
                runtime.fetchPods(text(cluster, "namespace"), text(cluster, "targetClusterName"), authHeader), Instant.now());
        boolean needsAll = !"POSTGRESQL".equals(cluster.get("engine"));
        if (state.runtime().state() != DatabaseRuntimeService.State.RUNNING || needsAll && state.readyServers() < state.servers()) {
            throw new DatabaseCommandException("All servers of the database must be running to change its password.");
        }
    }

    private Map<String, Object> requireSingle(UUID id) {
        return gitOps.findSingleDatabase(id.toString()).orElseThrow();
    }

    private void requireOwner(UUID id, Authentication user) {
        UUID workspaceId = databases.getDatabaseById(id).orElseThrow().getWorkspaceId();
        if (!workspaces.canAccessWorkspace(workspaceId, user)) {
            throw new NotAllowedException();
        }
    }

    private void requireNamespace(String namespace, Authentication user) {
        if (!workspaces.canAccessNamespace(namespace, user)) {
            throw new NotAllowedException();
        }
    }

    private static class NotAllowedException extends RuntimeException {}

    private static String requested(PasswordRequest request) {
        return request == null || !StringUtils.hasText(request.password()) ? null : request.password();
    }

    private static Map<String, Object> passwordAnswer(String id, NewPassword changed, String message) {
        return Map.of("deploymentId", id, "username", changed.username(), "password", changed.password(),
                "status", "CHANGED", "message", message);
    }

    private static String profileOf(String size) {
        return size == null ? null : switch (size.toLowerCase(Locale.ROOT)) {
            case "small" -> "SMALL_1C_2G";
            case "medium" -> "MEDIUM_2C_4G";
            case "large" -> "LARGE_4C_8G";
            default -> throw new IllegalArgumentException("Choose one of the offered sizes.");
        };
    }

    private static String text(Map<String, Object> details, String key) {
        return details.get(key) == null ? "" : details.get(key).toString();
    }

    @ExceptionHandler
    ResponseEntity<?> handle(NotAllowedException ex) {
        return answer(HttpStatus.FORBIDDEN, "You do not have access to this database.");
    }

    @ExceptionHandler
    ResponseEntity<?> handle(NoSuchElementException ex) {
        return answer(HttpStatus.NOT_FOUND, "This database was not found.");
    }

    @ExceptionHandler
    ResponseEntity<?> handle(IllegalArgumentException ex) {
        return answer(HttpStatus.BAD_REQUEST, ex.getMessage());
    }

    @ExceptionHandler
    ResponseEntity<?> handle(DatabaseCommandException ex) {
        return answer(HttpStatus.CONFLICT, ex.getMessage());
    }

    /** GitHub could not be reached or refused. */
    @ExceptionHandler
    ResponseEntity<?> handle(IllegalStateException ex) {
        log.error("A change of a database could not be saved: {}", ex.getMessage());
        return answer(HttpStatus.SERVICE_UNAVAILABLE, "The change could not be saved. Nothing was changed. Please try again.");
    }

    private static ResponseEntity<?> answer(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}

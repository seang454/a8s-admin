package co.istad.cluster.application.rest;

import co.istad.cluster.application.agent.DatabaseAccess;
import co.istad.cluster.application.agent.DatabasePodService;
import co.istad.cluster.application.agent.PodCommandRunner;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What the database service needs from a cluster. Only database pods, and only in a namespace of the caller. */
@RestController
@RequestMapping("/api/v1/clusters/database-pods")
@RequiredArgsConstructor
public class DatabasePodController {

    private static final Logger AUDIT = LoggerFactory.getLogger("k8s-audit");
    /** Becomes part of a Kubernetes address. */
    static final String NAME = "[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?";

    private final DatabaseAccess access;
    private final DatabasePodService databases;

    public record PodRequest(
            @NotNull UUID clusterId,
            @NotBlank @Pattern(regexp = NAME) String namespace,
            @NotBlank @Pattern(regexp = NAME) String pod
    ) {}

    public record CommandRequest(
            @NotNull UUID clusterId,
            @NotBlank @Pattern(regexp = NAME) String namespace,
            @NotBlank @Pattern(regexp = NAME) String pod,
            @NotBlank @Pattern(regexp = NAME) String container,
            @NotBlank String script
    ) {}

    /** @param engine only for a database cluster */
    public record DisksRequest(
            @NotNull UUID clusterId,
            @NotBlank @Pattern(regexp = NAME) String namespace,
            @NotBlank @Pattern(regexp = NAME) String release,
            @Pattern(regexp = "[A-Za-z]+") String engine
    ) {}

    @PostMapping("/disks")
    public ResponseEntity<DatabasePodService.Disks> findDisks(@Valid @RequestBody DisksRequest request, Authentication authentication) {
        return access.mayUse(request.clusterId(), request.namespace(), authentication)
                ? ResponseEntity.ok(databases.findDisks(request.clusterId(), request.namespace(), request.release(), request.engine()))
                : ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @PostMapping("/disks/delete")
    public ResponseEntity<DatabasePodService.Disks> deleteDisks(@Valid @RequestBody DisksRequest request, Authentication authentication) {
        boolean allowed = access.mayUse(request.clusterId(), request.namespace(), authentication);
        AUDIT.info("actor={} cluster={} action=database-disks-delete namespace={} database={} engine={} allowed={}", authentication.getName(),
                request.clusterId(), request.namespace(), request.release(), request.engine(), allowed);
        return allowed
                ? ResponseEntity.ok(databases.deleteDisks(request.clusterId(), request.namespace(), request.release(), request.engine()))
                : ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @GetMapping("/usage")
    public ResponseEntity<Map<String, Object>> getUsage(
            @RequestParam UUID clusterId, @RequestParam String namespace, Authentication authentication
    ) {
        if (!namespace.matches(NAME) || !access.mayUse(clusterId, namespace, authentication)) {
            return ResponseEntity.ok(Map.of("reachable", false, "pods", List.of()));
        }
        return ResponseEntity.ok(databases.usage(clusterId, namespace));
    }

    @GetMapping("/logs")
    public ResponseEntity<Map<String, Object>> getLogs(
            @RequestParam UUID clusterId, @RequestParam String namespace, @RequestParam String pod,
            @RequestParam(defaultValue = "200") int lines, Authentication authentication
    ) {
        if (!namespace.matches(NAME) || !pod.matches(NAME)) {
            return ResponseEntity.badRequest().build();
        }
        HttpStatus refusal = refusal(clusterId, namespace, pod, authentication);
        if (refusal != null) {
            return ResponseEntity.status(refusal).build();
        }
        String log = databases.logs(clusterId, namespace, pod, Math.clamp(lines, 1, 1000));
        return ResponseEntity.ok(Map.of("log", log == null ? "" : log));
    }

    @PostMapping("/run")
    public ResponseEntity<Map<String, Object>> run(@Valid @RequestBody CommandRequest request, Authentication authentication) {
        HttpStatus refusal = refusal(request.clusterId(), request.namespace(), request.pod(), authentication);
        // never the script itself: it may hold a password
        AUDIT.info("actor={} cluster={} action=database-run namespace={} pod={} allowed={}", authentication.getName(),
                request.clusterId(), request.namespace(), request.pod(), refusal == null);
        if (refusal != null) {
            return ResponseEntity.status(refusal).build();
        }
        PodCommandRunner.Result result = databases.run(
                request.clusterId(), request.namespace(), request.pod(), request.container(), request.script());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("exitCode", result.exitCode());
        body.put("output", result.output());
        body.put("error", result.error());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/restart")
    public ResponseEntity<Void> restart(@Valid @RequestBody PodRequest request, Authentication authentication) {
        HttpStatus refusal = refusal(request.clusterId(), request.namespace(), request.pod(), authentication);
        AUDIT.info("actor={} cluster={} action=database-restart namespace={} pod={} allowed={}", authentication.getName(),
                request.clusterId(), request.namespace(), request.pod(), refusal == null);
        if (refusal != null) {
            return ResponseEntity.status(refusal).build();
        }
        return databases.restart(request.clusterId(), request.namespace(), request.pod())
                ? ResponseEntity.noContent().build() : ResponseEntity.status(HttpStatus.BAD_GATEWAY).build();
    }

    private HttpStatus refusal(UUID clusterId, String namespace, String pod, Authentication authentication) {
        if (!access.mayUse(clusterId, namespace, authentication)) {
            return HttpStatus.FORBIDDEN;
        }
        return databases.isDatabase(clusterId, namespace, pod) ? null : HttpStatus.NOT_FOUND;
    }
}

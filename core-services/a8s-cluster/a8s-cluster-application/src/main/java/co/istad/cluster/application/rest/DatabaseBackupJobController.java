package co.istad.cluster.application.rest;

import co.istad.cluster.application.agent.DatabaseAccess;
import co.istad.cluster.application.agent.DatabaseJobService;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

/**
 * Starts and watches backup jobs. Open to requests without a login, because scheduled backups run while the owner is
 * away; those must bring the permit that the owner got for this one database.
 */
@RestController
@RequestMapping("/api/v1/clusters/database-backups")
@RequiredArgsConstructor
public class DatabaseBackupJobController {

    public static final String PERMIT = "X-A8S-Backup-Permit";
    private static final Logger AUDIT = LoggerFactory.getLogger("k8s-audit");
    private static final String JOB = "a8s-(backup|restore)-[0-9a-f]{32}";

    private final DatabaseAccess access;
    private final DatabaseJobService jobs;

    public record Database(
            @NotNull UUID clusterId,
            @NotBlank @Pattern(regexp = DatabasePodController.NAME) String namespace,
            @NotBlank @Pattern(regexp = DatabasePodController.NAME) String pod
    ) {}

    public record JobRequest(
            @NotNull @Valid Database database,
            @NotBlank @Pattern(regexp = JOB) String name,
            boolean restore,
            @NotBlank @Pattern(regexp = "https?://.+") String url
    ) {}

    @PostMapping("/permit")
    public ResponseEntity<?> permit(@Valid @RequestBody Database database, Authentication authentication) {
        if (!access.mayUse(database.clusterId(), database.namespace(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(Map.of("permit", access.permit(database.clusterId(), database.namespace(), database.pod())));
    }

    @PostMapping("/jobs")
    public ResponseEntity<?> start(
            @Valid @RequestBody JobRequest request, @RequestHeader(value = PERMIT, required = false) String permit
    ) {
        Database database = request.database();
        boolean allowed = access.isPermit(permit, database.clusterId(), database.namespace(), database.pod());
        AUDIT.info("cluster={} action={} namespace={} pod={} job={} allowed={}", database.clusterId(),
                request.restore() ? "database-restore" : "database-backup", database.namespace(), database.pod(), request.name(), allowed);
        if (!allowed) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        jobs.start(database.clusterId(), database.namespace(), database.pod(), request.restore(), request.name(), request.url());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @GetMapping("/jobs/{name}")
    public ResponseEntity<?> status(
            @PathVariable String name, @RequestParam UUID clusterId, @RequestParam String namespace, @RequestParam String pod,
            @RequestHeader(value = PERMIT, required = false) String permit
    ) {
        if (!name.matches(JOB) || !access.isPermit(permit, clusterId, namespace, pod)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(jobs.status(clusterId, namespace, name));
    }

    @DeleteMapping("/jobs/{name}")
    public ResponseEntity<?> stop(
            @PathVariable String name, @RequestParam UUID clusterId, @RequestParam String namespace, @RequestParam String pod,
            @RequestHeader(value = PERMIT, required = false) String permit
    ) {
        if (!name.matches(JOB) || !access.isPermit(permit, clusterId, namespace, pod)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        jobs.stop(clusterId, namespace, name);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler
    ResponseEntity<?> handle(DatabaseJobService.JobException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", ex.getMessage()));
    }
}

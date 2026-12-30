package co.istad.backup.application.rest;

import co.istad.backup.application.dto.BackupResponses.Restore;
import co.istad.backup.application.dto.BackupResponses.Run;
import co.istad.backup.application.dto.BackupResponses.Settings;
import co.istad.backup.application.dto.BackupResponses.Started;
import co.istad.backup.domain.BackupRun;
import co.istad.backup.service.BackupException;
import co.istad.backup.service.BackupException.Reason;
import co.istad.backup.service.BackupService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** The database service decides who may see a database, so each call goes on with the token of the caller. */
@RestController
@RequestMapping("/api/backups")
@RequiredArgsConstructor
public class BackupController {

    private final BackupService backups;

    public record SettingsRequest(Boolean enabled, String retentionPolicy, String schedule, Instant scheduleStartAt) {}

    @GetMapping("/settings/{type}/{id}")
    public Settings settings(@PathVariable String type, @PathVariable UUID id, @RequestHeader(HttpHeaders.AUTHORIZATION) String caller) {
        requireSingle(type);
        return Settings.of(backups.overview(id, caller));
    }

    @PostMapping("/settings/{type}/{id}")
    public Settings saveSettings(@PathVariable String type, @PathVariable UUID id, @RequestBody SettingsRequest request,
                                 @RequestHeader(HttpHeaders.AUTHORIZATION) String caller) {
        requireSingle(type);
        String keep = request.retentionPolicy() == null || request.retentionPolicy().isBlank() ? "5" : request.retentionPolicy().trim();
        if (!keep.matches("[0-9]{1,3}")) {
            throw new BackupException(Reason.INVALID, "Keep between 1 and 100 backups.");
        }
        return Settings.of(backups.savePlan(id, Boolean.TRUE.equals(request.enabled()), request.schedule(), request.scheduleStartAt(),
                Integer.parseInt(keep), caller));
    }

    @PostMapping("/trigger/{type}/{id}")
    public ResponseEntity<Started> backUp(@PathVariable String type, @PathVariable UUID id,
                                          @RequestHeader(HttpHeaders.AUTHORIZATION) String caller) {
        requireSingle(type);
        BackupRun run = backups.backUp(id, caller);
        return ResponseEntity.accepted().body(new Started(id, run.getStatus().name(), "The backup is running.", Run.of(run)));
    }

    @PostMapping("/restore/{type}/{id}/{runId}")
    public ResponseEntity<Restore> restore(@PathVariable String type, @PathVariable UUID id, @PathVariable UUID runId,
                                           @RequestHeader(HttpHeaders.AUTHORIZATION) String caller) {
        requireSingle(type);
        return ResponseEntity.accepted().body(answer(backups.restore(id, runId, caller), "The restore is running."));
    }

    @PostMapping("/restore/{type}/{id}/{runId}/cancel")
    public Restore cancelRestore(@PathVariable String type, @PathVariable UUID id, @PathVariable UUID runId,
                                 @RequestHeader(HttpHeaders.AUTHORIZATION) String caller) {
        requireSingle(type);
        BackupRun run = backups.cancelRestore(id, runId, caller);
        return answer(run, run.getRestoreMessage());
    }

    private static Restore answer(BackupRun run, String message) {
        return new Restore(run.getTarget().databaseId(), run.getId(), run.getRestoreStatus().name(), message, run.getRestoreCompletedAt());
    }

    @DeleteMapping("/{type}/{id}/{runId}")
    public ResponseEntity<Void> delete(@PathVariable String type, @PathVariable UUID id, @PathVariable UUID runId,
                                       @RequestHeader(HttpHeaders.AUTHORIZATION) String caller) {
        requireSingle(type);
        backups.delete(id, runId, caller);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/download/{type}/{id}/{runId}")
    public ResponseEntity<InputStreamResource> download(@PathVariable String type, @PathVariable UUID id, @PathVariable UUID runId,
                                                        @RequestHeader(HttpHeaders.AUTHORIZATION) String caller) {
        requireSingle(type);
        BackupService.File file = backups.download(id, runId, caller);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(file.size())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.name()).build().toString())
                .body(new InputStreamResource(file.content()));
    }

    private static void requireSingle(String type) {
        if (!"SINGLE".equalsIgnoreCase(type)) {
            throw new BackupException(Reason.INVALID, "A8S cannot back up database clusters yet.");
        }
    }

    @ExceptionHandler
    ResponseEntity<?> handle(BackupException ex) {
        HttpStatus status = switch (ex.getReason()) {
            case INVALID -> HttpStatus.BAD_REQUEST;
            case FORBIDDEN -> HttpStatus.FORBIDDEN;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
            case UNAVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", ex.getMessage()));
    }
}

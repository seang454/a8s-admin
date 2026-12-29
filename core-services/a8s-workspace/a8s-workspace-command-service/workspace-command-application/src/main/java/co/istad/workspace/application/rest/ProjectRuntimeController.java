package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.workspace.application.service.ProjectDiagnosisService;
import co.istad.workspace.application.service.ProjectDiagnosisService.Diagnosis;
import co.istad.workspace.application.service.ProjectRuntimeService;
import co.istad.workspace.application.service.ProjectRuntimeService.Runtime;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Whether single-app projects really run, and what they write into their log. */
@RestController
@RequestMapping("/api/v1/projects")
@RequiredArgsConstructor
public class ProjectRuntimeController {

    private final GetProjectUseCase getProjectUseCase;
    private final GetWorkspaceUseCase getWorkspaceUseCase;
    private final ProjectRuntimeService runtimeService;
    private final ProjectDiagnosisService diagnosisService;

    @GetMapping("/{id}/runtime-pods")
    public ResponseEntity<?> getRuntime(
            @PathVariable UUID id,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        return refuse(project, authentication)
                .orElseGet(() -> ResponseEntity.ok(runtimeService.read(project, namespaceOf(project), authHeader)));
    }

    @GetMapping("/{id}/runtime-logs")
    public ResponseEntity<?> getLog(
            @PathVariable UUID id,
            @RequestParam String podName,
            @RequestParam(defaultValue = "300") int tailLines,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        return refuse(project, authentication).orElseGet(() -> {
            String namespace = namespaceOf(project);
            // Only the pods of this project: the name comes from the caller
            Runtime runtime = runtimeService.read(project, namespace, authHeader);
            if (runtime.pods().stream().noneMatch(pod -> pod.name().equals(podName))) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "This part of the app does not exist any more."));
            }
            return ResponseEntity.ok(runtimeService.readLog(project, namespace, podName, tailLines, authHeader));
        });
    }

    /**
     * What went wrong with a deployment, and what helps. An empty object when nothing is known to be wrong.
     *
     * @param deployment the id of an earlier one; the newest when it is not given
     */
    @GetMapping("/{id}/diagnosis")
    public ResponseEntity<?> getDiagnosis(
            @PathVariable UUID id,
            @RequestParam(required = false) UUID deployment,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        ProjectAggregate project = getProjectUseCase.getProjectById(id).orElse(null);
        return refuse(project, authentication).orElseGet(() -> {
            // The services of a microservices project are built and run in another way
            Optional<Diagnosis> diagnosis = "MONOLITHIC".equalsIgnoreCase(project.getArchitectureType())
                    ? diagnosisService.diagnose(project, namespaceOf(project), deployment, authHeader) : Optional.empty();
            return diagnosis.isPresent() ? ResponseEntity.ok(diagnosis.get()) : ResponseEntity.ok(Map.of());
        });
    }

    /** The state of every deployed single-app project of the caller, with one question per namespace and cluster. */
    @GetMapping("/runtime-states")
    public ResponseEntity<Map<String, Object>> getStates(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        UUID caller = TenantSecurityUtils.resolveCallerUserId(authentication);
        Map<String, Object> states = new LinkedHashMap<>();
        if (caller == null) {
            return ResponseEntity.ok(states);
        }
        Map<List<String>, List<Map<String, Object>>> asked = new HashMap<>();
        for (WorkspaceAggregate workspace : getWorkspaceUseCase.getWorkspacesByUserUuid(caller)) {
            for (ProjectAggregate project : getProjectUseCase.getProjectsByWorkspaceId(workspace.getId())) {
                if (!"MONOLITHIC".equalsIgnoreCase(project.getArchitectureType()) || !MonolithBuildStarter.isLive(project)) {
                    continue;
                }
                List<String> place = List.of(MonolithBuildStarter.namespaceOf(workspace), runtimeService.clusterOf(project));
                if (!asked.containsKey(place)) {
                    asked.put(place, runtimeService.fetchPods(place.get(0), place.get(1), authHeader));
                }
                states.put(project.getId().toString(), runtimeService.read(project, asked.get(place)).state());
            }
        }
        return ResponseEntity.ok(states);
    }

    private String namespaceOf(ProjectAggregate project) {
        return getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).map(MonolithBuildStarter::namespaceOf).orElse("");
    }

    private static Optional<ResponseEntity<?>> refuse(ProjectAggregate project, Authentication authentication) {
        if (project == null) {
            return Optional.of(ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Project not found.")));
        }
        return TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)
                ? Optional.empty()
                : Optional.of(ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden.")));
    }
}

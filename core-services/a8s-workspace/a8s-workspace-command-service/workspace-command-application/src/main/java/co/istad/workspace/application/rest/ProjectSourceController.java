package co.istad.workspace.application.rest;

import co.istad.workspace.application.service.ProjectSourceArchives;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** Hands an uploaded ZIP file to Jenkins, which has no login here: the link itself is the permission. */
@RestController
@RequiredArgsConstructor
public class ProjectSourceController {

    private final ProjectSourceArchives archives;

    @GetMapping(ProjectSourceArchives.DOWNLOAD_PATH + "{link}")
    public ResponseEntity<Resource> download(@PathVariable String link) {
        return archives.find(link)
                .map(file -> ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType("application/zip"))
                        .cacheControl(CacheControl.noStore())
                        .<Resource>body(new FileSystemResource(file)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}

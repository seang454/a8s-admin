package co.istad.workspace.application.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.DigestInputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * The ZIP files people deploy instead of a Git repository. Jenkins gets one through a link that holds an encrypted
 * note of the file and of the time it may be used, so nothing else has to be stored or published for it.
 * Several instances of this service must share the folder.
 */
@Service
@Slf4j
public class ProjectSourceArchives {

    public static final long MAX_BYTES = 25L * 1024 * 1024;
    public static final String DOWNLOAD_PATH = "/api/v1/project-sources/";
    static final int MAX_FILES = 20_000;
    static final long MAX_UNPACKED_BYTES = 500L * 1024 * 1024;
    /** A build may wait for its turn first, and downloads the file twice. */
    private static final Duration LINK_LIFETIME = Duration.ofHours(3);
    private static final String LINK_OWNER = "project-source-link";
    private static final int KEPT_VERSIONS = 2;

    private final Path folder;
    private final String publicBaseUrl;
    private final SettingsEncryptor encryptor;

    public ProjectSourceArchives(
            @Value("${a8s.project-sources.folder:${user.home}/.a8s/project-sources}") Path folder,
            @Value("${a8s.public-base-url:http://localhost:9999}") String publicBaseUrl,
            SettingsEncryptor encryptor
    ) {
        this.folder = folder;
        this.publicBaseUrl = publicBaseUrl.replaceAll("/+$", "");
        this.encryptor = encryptor;
    }

    /** The message is written for the person who chose the file. */
    public static class UnusableArchiveException extends Exception {
        UnusableArchiveException(String message) {
            super(message);
        }
    }

    /** A checked file that no project has yet. Closing removes it, unless it was kept. */
    public record Upload(Path file, String sha256) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            Files.deleteIfExists(file);
        }
    }

    public Upload check(InputStream content) throws IOException, UnusableArchiveException {
        Files.createDirectories(folder);
        Path file = Files.createTempFile(folder, "upload-", ".tmp");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(content, digest); OutputStream out = Files.newOutputStream(file)) {
                if (copy(in, out, MAX_BYTES) > MAX_BYTES) {
                    throw new UnusableArchiveException("The ZIP file is larger than " + MAX_BYTES / 1024 / 1024
                            + " MB. Leave out folders such as node_modules, vendor, target and .git.");
                }
            }
            checkContents(file);
            return new Upload(file, HexFormat.of().formatHex(digest.digest()));
        } catch (GeneralSecurityException ex) {
            Files.deleteIfExists(file);
            throw new IllegalStateException(ex);
        } catch (IOException | UnusableArchiveException | RuntimeException ex) {
            Files.deleteIfExists(file);
            throw ex;
        }
    }

    private static void checkContents(Path file) throws IOException, UnusableArchiveException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            if (zip.size() > MAX_FILES) {
                throw new UnusableArchiveException("The ZIP file holds more than " + MAX_FILES
                        + " files. Leave out folders such as node_modules, vendor and .git.");
            }
            long unpacked = 0;
            boolean empty = true;
            for (ZipEntry entry : Collections.list(zip.entries())) {
                if (!isInside(entry.getName())) {
                    throw new UnusableArchiveException("The ZIP file holds a file that would be written outside of the project.");
                }
                if (entry.isDirectory()) {
                    continue;
                }
                empty = false;
                // Really read, because the size a ZIP file states about itself can be wrong
                try (InputStream in = zip.getInputStream(entry)) {
                    unpacked += copy(in, OutputStream.nullOutputStream(), MAX_UNPACKED_BYTES - unpacked);
                }
                if (unpacked > MAX_UNPACKED_BYTES) {
                    throw new UnusableArchiveException("The ZIP file is too large when it is unpacked.");
                }
            }
            if (empty) {
                throw new UnusableArchiveException("The ZIP file is empty.");
            }
        } catch (ZipException ex) {
            throw new UnusableArchiveException(String.valueOf(ex.getMessage()).contains("encrypted")
                    ? "The ZIP file is protected with a password. Create it without one."
                    : "This is not a ZIP file, or it is damaged.");
        }
    }

    /** Some Windows programs write "\" between folders. */
    private static boolean isInside(String name) {
        String path = name.replace('\\', '/');
        return !path.isBlank() && !path.startsWith("/") && !path.matches("[A-Za-z]:.*") && path.indexOf('\0') < 0
                && Arrays.stream(path.split("/")).noneMatch(".."::equals);
    }

    /** Copies at most one byte more than the limit, so the caller can see that it was reached. */
    private static long copy(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        while (total <= limit) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, limit + 1 - total));
            if (read < 0) {
                return total;
            }
            out.write(buffer, 0, read);
            total += read;
        }
        return total;
    }

    /** Makes the file the newest version of the project. */
    public void keep(UUID projectId, Upload upload) throws IOException {
        Path versions = Files.createDirectories(folder.resolve(projectId.toString()));
        Path target = versions.resolve(upload.sha256() + ".zip");
        Files.move(upload.file(), target, StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(target, FileTime.from(Instant.now()));
        // The one before may still be in use by a build
        for (Path old : versions(projectId).stream().skip(KEPT_VERSIONS).toList()) {
            Files.deleteIfExists(old);
        }
    }

    public boolean exists(UUID projectId) {
        return !versions(projectId).isEmpty();
    }

    /** A link to the newest version that only works for a few hours. */
    public Optional<String> createDownloadUrl(UUID projectId) {
        return versions(projectId).stream().findFirst().map(file -> {
            String note = projectId + "/" + file.getFileName() + " " + Instant.now().plus(LINK_LIFETIME).getEpochSecond();
            try {
                return publicBaseUrl + DOWNLOAD_PATH
                        + encryptor.encrypt(note, LINK_OWNER).replace("v1:", "").replace('+', '-').replace('/', '_').replace("=", "");
            } catch (GeneralSecurityException | IOException ex) {
                throw new IllegalStateException("The link to the ZIP file could not be created.", ex);
            }
        });
    }

    /** The file of a link; empty when the link is not from here or too old. */
    public Optional<Path> find(String link) {
        try {
            String[] note = encryptor.decrypt("v1:" + link.replace('-', '+').replace('_', '/'), LINK_OWNER).split(" ");
            Path file = folder.resolve(note[0]);
            return Instant.now().getEpochSecond() < Long.parseLong(note[1]) && Files.isRegularFile(file)
                    ? Optional.of(file) : Optional.empty();
        } catch (GeneralSecurityException | IOException | RuntimeException ex) {
            return Optional.empty();
        }
    }

    public void delete(UUID projectId) {
        try {
            for (Path file : versions(projectId)) {
                Files.deleteIfExists(file);
            }
            Files.deleteIfExists(folder.resolve(projectId.toString()));
        } catch (IOException ex) {
            log.warn("The ZIP files of project {} could not be deleted: {}", projectId, ex.getMessage());
        }
    }

    /** Newest first. */
    private List<Path> versions(UUID projectId) {
        Path versions = folder.resolve(projectId.toString());
        if (!Files.isDirectory(versions)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(versions)) {
            return files.filter(file -> file.getFileName().toString().endsWith(".zip"))
                    .sorted(Comparator.comparing((Path file) -> file.toFile().lastModified()).reversed())
                    .toList();
        } catch (IOException ex) {
            throw new IllegalStateException("The ZIP files of project " + projectId + " cannot be read.", ex);
        }
    }
}

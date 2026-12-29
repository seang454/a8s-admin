package co.istad.workspace.application.service;

import co.istad.workspace.application.rest.ProjectSourceController;
import co.istad.workspace.application.service.ProjectSourceArchives.UnusableArchiveException;
import co.istad.workspace.application.service.ProjectSourceArchives.Upload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectSourceArchivesTest {

    @TempDir
    Path home;
    private final UUID project = UUID.randomUUID();
    private SettingsEncryptor encryptor;
    private ProjectSourceArchives archives;

    @BeforeEach
    void setUp() {
        encryptor = new SettingsEncryptor("", home.resolve("settings.key"));
        archives = new ProjectSourceArchives(home.resolve("sources"), "https://a8s.test/", encryptor);
    }

    static byte[] zip(String... names) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                if (!name.endsWith("/")) {
                    zip.write(("content of " + name).getBytes(StandardCharsets.UTF_8));
                }
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private String refusal(byte[] content) throws IOException {
        String message = assertThrows(UnusableArchiveException.class, () -> archives.check(new ByteArrayInputStream(content))).getMessage();
        try (var files = Files.list(home.resolve("sources"))) {
            assertEquals(0, files.count(), "nothing is left of a refused file");
        }
        return message;
    }

    private void keep(byte[] content) throws Exception {
        try (Upload upload = archives.check(new ByteArrayInputStream(content))) {
            archives.keep(project, upload);
        }
    }

    private String link() {
        String url = archives.createDownloadUrl(project).orElseThrow();
        assertTrue(url.matches("https://a8s\\.test/api/v1/project-sources/[A-Za-z0-9_-]+"), url);
        assertFalse(url.contains(project.toString()));
        return url.substring(url.lastIndexOf('/') + 1);
    }

    @Test
    void anUploadedProjectCanBeDownloadedWithItsLink() throws Exception {
        byte[] content = zip("shop/", "shop/package.json", "shop\\src\\index.js");
        keep(content);
        assertTrue(archives.exists(project));
        assertArrayEquals(content, Files.readAllBytes(archives.find(link()).orElseThrow()));

        var response = new ProjectSourceController(archives).download(link());
        assertEquals(200, response.getStatusCode().value());
        assertEquals("application/zip", response.getHeaders().getContentType().toString());
    }

    @Test
    void aRunningBuildKeepsItsVersionWhenANewOneIsUploaded() throws Exception {
        keep(zip("one.txt"));
        String first = link();
        Files.setLastModifiedTime(archives.find(first).orElseThrow(), java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(60)));
        keep(zip("two.txt"));
        assertArrayEquals(zip("one.txt"), zip("one.txt").length == Files.size(archives.find(first).orElseThrow()) ? zip("one.txt") : null);
        assertFalse(archives.find(first).equals(archives.find(link())));
        Files.setLastModifiedTime(archives.find(link()).orElseThrow(), java.nio.file.attribute.FileTime.from(Instant.now().minusSeconds(30)));
        keep(zip("three.txt"));
        assertTrue(archives.find(first).isEmpty(), "only two versions are kept");
    }

    @Test
    void otherLinksAreWorthNothing() throws Exception {
        keep(zip("a.txt"));
        String good = link();
        String file = archives.find(good).orElseThrow().getFileName().toString();
        String expired = encryptor.encrypt(project + "/" + file + " " + Instant.now().minusSeconds(1).getEpochSecond(), "project-source-link");
        String setting = encryptor.encrypt(project + "/" + file + " " + Instant.now().plusSeconds(99).getEpochSecond(), project.toString());
        for (String link : new String[]{"", "x", "..", project.toString(), good.substring(0, good.length() - 2) + "AA",
                expired.replace("v1:", ""), setting.replace("v1:", "")}) {
            assertTrue(archives.find(link).isEmpty(), link);
            assertEquals(404, new ProjectSourceController(archives).download(link).getStatusCode().value());
        }
        archives.delete(project);
        assertTrue(archives.find(good).isEmpty());
        assertFalse(archives.exists(project));
        assertTrue(archives.createDownloadUrl(project).isEmpty());
    }

    @Test
    void unusableFilesAreExplained() throws Exception {
        assertTrue(refusal("hello".getBytes(StandardCharsets.UTF_8)).contains("not a ZIP file"));
        byte[] cut = zip("a.txt", "b.txt");
        assertTrue(refusal(java.util.Arrays.copyOf(cut, cut.length - 30)).contains("damaged"));
        assertTrue(refusal(zip()).contains("empty") || refusal(zip()).contains("not a ZIP"));
        assertTrue(refusal(zip("folder/")).contains("empty"));

        byte[] locked = zip("a.txt");
        locked[6] |= 1;
        for (int i = 0; i < locked.length - 4; i++) {
            if (locked[i] == 'P' && locked[i + 1] == 'K' && locked[i + 2] == 1 && locked[i + 3] == 2) {
                locked[i + 8] |= 1;
            }
        }
        assertTrue(refusal(locked).contains("password"));
    }

    @Test
    void filesOutsideOfTheProjectAreRefused() throws Exception {
        for (String name : new String[]{"../evil.sh", "a/../../evil.sh", "/etc/cron.d/x", "..\\evil.bat", "C:\\Windows\\x", "a\\..\\..\\x"}) {
            assertTrue(refusal(zip("ok.txt", name)).contains("outside of the project"), name);
        }
        keep(zip("ok/..hidden/file...txt"));
    }

    @Test
    void tooLargeFilesAreRefusedWithoutReadingAllOfThem() throws Exception {
        long[] read = {0};
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                return 0;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                read[0] += length;
                return length;
            }
        };
        assertTrue(assertThrows(UnusableArchiveException.class, () -> archives.check(endless)).getMessage().contains("25 MB"));
        assertTrue(read[0] <= ProjectSourceArchives.MAX_BYTES + 1);

        // Half a megabyte that becomes more than 500
        ByteArrayOutputStream bomb = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bomb)) {
            zip.putNextEntry(new ZipEntry("zeros"));
            byte[] zeros = new byte[1024 * 1024];
            for (int i = 0; i < 501; i++) {
                zip.write(zeros);
            }
            zip.closeEntry();
        }
        assertTrue(bomb.size() < 1024 * 1024);
        assertTrue(refusal(bomb.toByteArray()).contains("too large when it is unpacked"));

        ByteArrayOutputStream many = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(many)) {
            for (int i = 0; i <= ProjectSourceArchives.MAX_FILES; i++) {
                zip.putNextEntry(new ZipEntry("f" + i));
            }
        }
        assertTrue(refusal(many.toByteArray()).contains("node_modules"));
    }
}

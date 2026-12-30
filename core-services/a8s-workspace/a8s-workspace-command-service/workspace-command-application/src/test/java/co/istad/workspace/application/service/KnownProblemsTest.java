package co.istad.workspace.application.service;

import co.istad.workspace.application.service.KnownProblems.Problem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lines come from real builds and apps. */
class KnownProblemsTest {

    private final KnownProblems known = new KnownProblems();

    private Problem build(String... lines) {
        return known.inBuild(String.join("\n", lines), List.of());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            #11 29.57 ERROR: Failed to build installable wheels for some pyproject.toml based projects (greenlet)|python-old|greenlet
            #11 85.31 pip._vendor.pyproject_hooks._impl.BackendUnavailable: Cannot import 'setuptools.build_meta'|python-old-builder|
            #14 0.541 ERROR: A8S does not know how to start this app. Add a "start" script to package.json.|no-start|
            #11 10.66 npm error peer typescript@">=4.0 <4.2" from @angular/compiler-cli@11.2.14|js-conflict|
            #12 7.664 Could not resolve "../data.json" from "src/App.vue"|js-file|../data.json, src/App.vue
            #10 0.523 Static HTML entrypoint not found (expected index.html, dist/index.html or public/index.html).|no-index|
            ERROR:   DATABASE_URL  (used in src/db.ts)|build-variable|DATABASE_URL
            ERROR: No app found at the top of the repository, but there is one in "web". Set Root Directory to "web" and deploy again.|no-app-in-folder|
            [2026-12-29T19:22:05.684Z] [ERROR] /src/main/java/App.java:[12,5] cannot find symbol|java-code|
            #9 21.1 /src/Program.cs(1,11): error CS0103: The name 'WebApplication' does not exist [/src/shop.csproj]|dotnet-code|
            #16 ERROR: failed to calculate checksum of ref a::b: "/dist": not found|dockerfile-file|/dist
            write /var/lib/docker/tmp: no space left on device|server-disk|
            #6 10.91 E: Failed to fetch http://deb.debian.org/debian-security/pool/u/unzip_6.0-26_amd64.deb  404  Not Found [IP: 192.0.2.1 80]|old-linux|
            #6 2.1 E: Unable to locate package php7-gd|linux-package|php7-gd
            """)
    void explainsTheReasonOfAFailedBuild(String line, String id, String values) {
        Problem problem = build("[build] Starting docker build for x", line, "ERROR: script returned exit code 1", "Finished: FAILURE");
        assertEquals(id, problem.id());
        assertEquals(values == null ? "" : values, String.join(", ", problem.values()));
        assertFalse(problem.steps().isEmpty());
        assertFalse(problem.evidence().startsWith("#"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            production.ERROR: No application encryption key has been specified. {"exception":"[object] (Illuminate)"}||laravel-key
            Unhandled exception. System.IO.IOException: The configured user limit (128) on the number of inotify instances has been reached||file-watchers
            PHP Fatal error: Uncaught Exception: Could not create the /var/www/html/data folder. in /var/www/html/index.php:597||write
            Error: connect ECONNREFUSED 127.0.0.1:5432||database-address
            django.db.utils.OperationalError: connection to server at "db" (10.0.0.1), port 5432 failed: Connection refused||database-address
            FATAL: password authentication failed for user "shop"||database-login
            KeyError: 'STRIPE_KEY'||variable
            Error: JWT_SECRET is not set||variable
            ModuleNotFoundError: No module named 'cv2'||python-module
            nothing special|OOMKilled|memory
            nothing special|ImagePullBackOff|image
            nothing special|Unschedulable|cluster-full
            Server running at http://localhost:4000||only-inside
            """)
    void explainsWhyAnAppDoesNotRun(String line, String reason, String id) {
        assertEquals(id, known.inApp(line, reason, List.of()).orElseThrow().id());
    }

    @Test
    void healthyAppsHaveNoProblem() {
        assertTrue(known.inApp("""
                Listening on http://0.0.0.0:3000 and http://localhost:3000
                Failed to export metrics to http://10.0.0.5:4318: connection refused
                10.0.0.9 - - "GET / HTTP/1.1" 200 12 "-" "kube-probe/1.34"
                """, "", List.of()).isEmpty());
    }

    @Test
    void theLatestErrorOfAnAppCounts() {
        assertEquals("database-login", known.inApp("""
                Note: could not add a column: no such table: subscriptions
                Listening on port 8080
                Access denied for user 'shop'@'10.0.0.1'
                TypeError: Cannot read properties of undefined
                """, "CrashLoopBackOff", List.of()).orElseThrow().id());
    }

    @Test
    void aHomePageWithAnErrorShowsTheErrorItself() {
        Problem problem = known.inApp("""
                ValueError: the shop has no owner
                10.0.0.9 - - "GET / HTTP/1.1" 500 12 "-" "kube-probe/1.34"
                """, "", List.of()).orElseThrow();
        assertEquals("home-page", problem.id());
        assertEquals(List.of("500"), problem.values());
        assertEquals("ValueError: the shop has no owner", problem.evidence());
    }

    @Test
    void repeatedCommandsAreNoErrors() {
        Problem problem = build(
                "[2026-12-29T20:37:03.099Z] #10 [build 4/4] RUN if x; then echo \"ERROR: This Go project has no main package\"; exit 1; fi",
                "+ echo Static HTML entrypoint not found",
                "#10 3.1 fatal: the shop is closed",
                "#6 10.27 Get:10 http://deb.debian.org/debian bullseye/main amd64 liberror-perl all 0.17029-1 [31.0 kB]",
                "#10 ERROR: process \"/bin/sh -c echo \\\"no .NET website or program that can run on Linux\\\"\" did not complete successfully: exit code: 1",
                "  14 | >>> echo \"The build made no index.html\"",
                "ERROR: failed to build: failed to solve: process \"/bin/sh -c no space left on device\"",
                "ERROR: script returned exit code 1");
        assertEquals("unknown-build", problem.id());
        assertEquals("fatal: the shop is closed", problem.evidence());
        assertNull(problem.action());
    }

    @Test
    void theCodeCheckIsOnlyBlamedWhenNothingWasBuilt() {
        String check = "15:42:31.886 ERROR Error during SonarScanner Engine execution";
        assertEquals("code-check", build(check).id());
        assertEquals("unknown-build", build(check, "[build] Starting docker build for x", "error: something new").id());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Error: login failed with password=hunter22|Error: login failed with password=***
            Error: postgres://shop:hunter22@db:5432/shop|Error: postgres://***@db:5432/shop
            Error: bad key base64:Zm9vYmFyZm9vYmFyZm9vYmFyZm9vYmE=|Error: bad key ***
            Error: "Authorization": "Bearer abc.def"|Error: "Authorization": "Bearer ***"
            Error: ghp_abcdefghijklmnop refused|Error: *** refused
            Error: my-own-secret is wrong|Error: *** is wrong
            """)
    void secretsNeverLeaveTheLog(String line, String shown) {
        assertEquals(shown, known.inBuild(line, List.of("my-own-secret", "", "abc")).evidence());
        assertEquals(shown, known.lastErrorOf(line, List.of("my-own-secret")));
    }

    @Test
    void anEmptyLogIsNoReasonToFail() {
        assertEquals("", build("").evidence());
        assertTrue(known.inApp(null, null, List.of()).isEmpty());
    }
}

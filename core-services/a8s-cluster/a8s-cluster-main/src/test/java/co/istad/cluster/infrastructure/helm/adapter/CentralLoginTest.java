package co.istad.cluster.infrastructure.helm.adapter;

import co.istad.cluster.infrastructure.helm.config.PlatformTelemetryProperties;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A real HTTPS server whose certificate, like the central cluster's, does not list the address it is reached on. */
class CentralLoginTest {

    @TempDir
    Path folder;
    private HttpsServer server;
    private final List<String> requests = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private KeyStore certificate(String name) throws Exception {
        Path file = folder.resolve(name + ".p12");
        Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "a", "-keyalg", "EC", "-dname", "CN=" + name, "-ext", "san=dns:" + name,
                "-ext", "bc=ca:true", "-storetype", "PKCS12", "-keystore", file.toString(), "-storepass", "changeit")
                .redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        assertThat(keytool.waitFor()).isZero();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(file)) {
            store.load(in, "changeit".toCharArray());
        }
        return store;
    }

    private void start(KeyStore store) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "changeit".toCharArray());
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"status\":\"success\"}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    private String ask(KeyStore trusted, String extra) throws Exception {
        String pem = "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder().encodeToString(trusted.getCertificate("a").getEncoded())
                + "\n-----END CERTIFICATE-----\n";
        Path file = folder.resolve("login");
        Files.writeString(file, """
                apiVersion: v1
                kind: Config
                current-context: central
                clusters:
                  - name: central
                    cluster:
                      server: https://127.0.0.1:%d
                      certificate-authority-data: %s
                %s
                contexts:
                  - name: central
                    context: {cluster: central, user: a8s-central-access, namespace: monitoring}
                users:
                  - name: a8s-central-access
                    user: {token: test-token}
                """.formatted(server.getAddress().getPort(), Base64.getEncoder().encodeToString(pem.getBytes()), extra));
        PlatformTelemetryProperties properties = new PlatformTelemetryProperties();
        properties.setCentralMonitoringKubeconfigPath(file.toString());
        CentralMonitoring central = new CentralMonitoring(properties);
        try {
            return central.readThanos("/api/v1/query?query=up%7Ba%3D%22b%22%7D");
        } finally {
            central.close();
        }
    }

    @Test
    void theNamedServerIsAcceptedOnAnyAddress() throws Exception {
        KeyStore store = certificate("kubernetes");
        start(store);
        assertThat(ask(store, "      tls-server-name: kubernetes")).contains("success");
        assertThat(requests).containsExactly(
                "/api/v1/namespaces/monitoring/services/http:thanos-querier:10902/proxy/api/v1/query?query=up%7Ba%3D%22b%22%7D Bearer test-token");
    }

    @Test
    void otherServersNeverSeeTheToken() throws Exception {
        KeyStore store = certificate("kubernetes");
        start(store);
        assertThatThrownBy(() -> ask(store, "")).hasMessageContaining("could not prove"); // no name: the address counts
        assertThatThrownBy(() -> ask(store, "      tls-server-name: other")).hasMessageContaining("could not prove");
        KeyStore stranger = certificate("stranger");
        assertThatThrownBy(() -> ask(stranger, "      tls-server-name: kubernetes")).hasMessageContaining("could not prove");
        assertThat(requests).isEmpty();
    }

    @Test
    void anOfflineCentralIsExplained() throws Exception {
        KeyStore store = certificate("kubernetes");
        start(store);
        server.stop(0);
        assertThatThrownBy(() -> ask(store, "      tls-server-name: kubernetes")).hasMessageContaining("cannot be reached");
    }
}

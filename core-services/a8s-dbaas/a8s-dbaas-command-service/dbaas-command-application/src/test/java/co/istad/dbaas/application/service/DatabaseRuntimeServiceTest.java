package co.istad.dbaas.application.service;

import co.istad.dbaas.application.service.DatabaseRuntimeService.State;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseRuntimeServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-30T10:00:00Z");
    private static final Map<String, Object> DATABASE =
            Map.of("releaseName", "shop", "chartName", "a8s-redis", "createdAt", "2026-12-30T09:58:00.123Z");

    private final DatabaseRuntimeService service = new DatabaseRuntimeService();

    private static Map<String, Object> pod(String instance, String chart, String created, Map<String, Object> state) {
        Map<String, Object> pod = new HashMap<>(state);
        pod.put("creationTimestamp", created);
        pod.put("labels", Map.of("app.kubernetes.io/instance", instance, "app.kubernetes.io/name", chart));
        return pod;
    }

    private State stateOf(List<Map<String, Object>> pods) {
        return service.read(DATABASE, pods, NOW).state();
    }

    private State stateOf(String created, Map<String, Object> state) {
        return stateOf(List.of(pod("shop", "a8s-redis", created, state)));
    }

    @Test
    void onlyItsOwnReadyPodMeansThatItRuns() {
        String created = "2026-12-30T09:59:00Z";
        assertEquals(State.RUNNING, stateOf(created, Map.of("ready", true)));
        assertEquals(State.PROVISIONING, stateOf(created, Map.of("ready", false, "status", "Running", "restarts", 0)));
        assertEquals(State.PROVISIONING, stateOf(List.of(
                pod("shop", "a8s-mysql", created, Map.of("ready", true)), pod("other", "a8s-redis", created, Map.of("ready", true)))));
        assertEquals(State.UNKNOWN, stateOf((List<Map<String, Object>>) null));
    }

    @Test
    void aDatabaseThatKeepsStoppingHasFailed() {
        String created = "2026-12-30T09:59:00Z";
        assertEquals(State.FAILED, stateOf(created, Map.of("ready", false, "reason", "CrashLoopBackOff", "restarts", 3)));
        assertEquals(State.FAILED, stateOf(created, Map.of("ready", false, "reason", "ImagePullBackOff")));
        assertEquals("OOMKilled", service.read(DATABASE,
                List.of(pod("shop", "a8s-redis", created, Map.of("ready", false, "reason", "OOMKilled"))), NOW).reason());
    }

    @Test
    void waitingIsNormalOnlyForSomeMinutes() {
        Map<String, Object> noRoom = Map.of("ready", false, "reason", "Unschedulable");
        assertEquals(State.PROVISIONING, stateOf("2026-12-30T09:59:00Z", noRoom));
        assertEquals(State.FAILED, stateOf("2026-12-30T09:40:00Z", noRoom));

        assertEquals(State.PROVISIONING, stateOf(List.of()));
        Map<String, Object> old = new HashMap<>(DATABASE);
        old.put("createdAt", "2026-12-30T09:30:00Z");
        assertEquals(State.FAILED, service.read(old, List.of(), NOW).state());
    }

    private static Map<String, Object> server(String name, boolean ready, String status) {
        return Map.of("name", name, "ready", ready, "status", status, "creationTimestamp", "2026-12-30T09:59:00Z", "labels", Map.of());
    }

    @Test
    void aClusterRunsWhenItsServersDo() {
        Map<String, Object> cluster = new HashMap<>(Map.of("releaseName", "shop", "engine", "POSTGRESQL", "instances", 2,
                "createdAt", "2026-12-30T09:58:00Z"));
        Map<String, Object> job = new HashMap<>(server("shop-postgresql-1-initdb-abcde", false, "Running"));
        job.put("labels", Map.of("job-name", "shop-postgresql-1-initdb"));
        Map<String, Object> other = server("shop2-postgresql-1", true, "Running");
        Map<String, Object> first = server("shop-postgresql-1", true, "Running");
        Map<String, Object> second = server("shop-postgresql-2", true, "Running");

        assertEquals(State.PROVISIONING, service.readCluster(cluster, List.of(other, job), NOW).runtime().state());
        assertEquals(0, service.readCluster(cluster, List.of(other, job), NOW).readyServers());
        assertEquals(State.PROVISIONING, service.readCluster(cluster, List.of(first), NOW).runtime().state());
        assertEquals(State.RUNNING, service.readCluster(cluster, List.of(first, second,
                server("shop-postgresql-1-initdb-abcde", false, "Succeeded")), NOW).runtime().state());
        assertEquals(State.UNKNOWN, service.readCluster(cluster, null, NOW).runtime().state());

        // it answers with one server, so it is no longer called starting after a while
        cluster.put("createdAt", "2026-12-30T09:00:00Z");
        var partly = service.readCluster(cluster, List.of(first), NOW);
        assertEquals(State.RUNNING, partly.runtime().state());
        assertEquals(1, partly.readyServers());
        assertEquals(2, partly.servers());
        assertNotEquals("The database is running.", partly.runtime().message());
        assertEquals(State.FAILED, service.readCluster(cluster, List.of(), NOW).runtime().state());

        Map<String, Object> broken = new HashMap<>(server("shop-postgresql-1", false, "Running"));
        broken.put("reason", "CrashLoopBackOff");
        assertEquals(State.FAILED, service.readCluster(cluster, List.of(broken, server("shop-postgresql-2", false, "Pending")), NOW).runtime().state());
    }

    @Test
    void anAddressNobodyListensOnIsNotReady() {
        assertFalse(service.acceptsPublicConnections("localhost", 1, "POSTGRESQL"));
    }

    /** Answers one connection with fixed bytes and keeps what it was asked. */
    private byte[] ask(String engine, byte[] greeting, byte[] answer, boolean expected) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<byte[]> asked = CompletableFuture.supplyAsync(() -> {
                try (Socket client = server.accept()) {
                    client.getOutputStream().write(greeting);
                    byte[] request = client.getInputStream().readNBytes(engine.equals("MYSQL") ? 36 : 26);
                    client.getOutputStream().write(answer);
                    return request;
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            });
            assertEquals(expected, service.acceptsPublicConnections("localhost", server.getLocalPort(), engine));
            return asked.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aSqlServerIsReadyOnlyWhenItInsistsOnEncryption() throws Exception {
        byte[] required = {4, 1, 0, 26, 0, 0, 1, 0, 0, 0, 11, 0, 6, 1, 0, 17, 0, 1, (byte) 0xFF, 16, 0, 16, 0, 0, 0, 3};
        byte[] optional = required.clone();
        optional[25] = 0;
        assertEquals(0x12, ask("SQLSERVER", new byte[0], required, true)[0]);
        ask("SQLSERVER", new byte[0], optional, false);
    }

    @Test
    void aMySqlServerIsAskedForEncryptionAfterItsGreeting() throws Exception {
        byte[] request = ask("MYSQL", new byte[]{3, 0, 0, 0, 10, '8', 0}, new byte[0], false);
        assertArrayEquals(new byte[]{32, 0, 0, 1}, Arrays.copyOf(request, 4));
        assertEquals((byte) 0x8A, request[5]); // encryption, protocol 4.1 and secure password
    }
}

package co.istad.dbaas.application.service;

import co.istad.dbaas.application.service.DatabaseRuntimeService.State;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    @Test
    void anAddressNobodyListensOnIsNotReady() {
        assertFalse(service.acceptsPublicConnections("localhost", 1, "POSTGRESQL"));
    }
}

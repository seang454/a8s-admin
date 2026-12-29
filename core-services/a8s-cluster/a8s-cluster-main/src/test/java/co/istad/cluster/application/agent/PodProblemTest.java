package co.istad.cluster.application.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PodProblemTest {

    private static Map<String, Object> problem(String status) throws Exception {
        Map<String, Object> row = new LinkedHashMap<>();
        ClusterHealthAgentService.putPodProblem(row, new ObjectMapper().readTree(status));
        return row;
    }

    private static Map<String, Object> container(String state, String last) throws Exception {
        return problem("{\"containerStatuses\":[{\"ready\":true},{\"ready\":false,\"state\":" + state + ",\"lastState\":" + last + "}]}");
    }

    @Test
    void theReasonThatHelpsIsGiven() throws Exception {
        assertEquals(Map.of("reason", "CrashLoopBackOff", "exitCode", 3),
                container("{\"waiting\":{\"reason\":\"CrashLoopBackOff\"}}", "{\"terminated\":{\"reason\":\"Error\",\"exitCode\":3}}"));
        assertEquals(Map.of("reason", "OOMKilled", "exitCode", 137),
                container("{\"waiting\":{\"reason\":\"CrashLoopBackOff\"}}", "{\"terminated\":{\"reason\":\"OOMKilled\",\"exitCode\":137}}"));
        assertEquals(Map.of("reason", "Error", "exitCode", 1), container("{\"terminated\":{\"reason\":\"Error\",\"exitCode\":1}}", "{}"));
        assertEquals(Map.of("reason", "ImagePullBackOff"), container("{\"waiting\":{\"reason\":\"ImagePullBackOff\"}}", "{}"));
        assertEquals(Map.of("reason", "Error", "exitCode", 3), container("{\"running\":{}}", "{\"terminated\":{\"reason\":\"Error\",\"exitCode\":3}}"));
    }

    @Test
    void aHealthyOrStartingPodHasNone() throws Exception {
        assertEquals(Map.of(), problem("{\"containerStatuses\":[{\"ready\":true,\"lastState\":{\"terminated\":{\"reason\":\"Error\"}}}]}"));
        assertEquals(Map.of(), container("{\"running\":{}}", "{}"));
        assertEquals(Map.of("reason", "Unschedulable"),
                problem("{\"conditions\":[{\"type\":\"PodScheduled\",\"status\":\"False\",\"reason\":\"Unschedulable\"}]}"));
    }
}

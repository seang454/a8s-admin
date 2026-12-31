package co.istad.monitoring.application.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsOverviewTest {

    private static final String NS = "namespace=\"ws-dara\"";

    private final Map<String, String> answers = new ConcurrentHashMap<>();
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final List<String> logins = new CopyOnWriteArrayList<>();
    private volatile long delay;
    private volatile String broken = "nothing";
    private volatile String warnings = "";
    private volatile int warnTimes = Integer.MAX_VALUE;
    private HttpServer server;
    private MetricsOverview overview;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", exchange -> {
            String query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
            asked.add(query);
            logins.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            String series = answers.entrySet().stream().filter(e -> query.contains(e.getKey())).map(Map.Entry::getValue).findFirst().orElse("");
            boolean incomplete = !warnings.isEmpty() && warnTimes-- > 0;
            byte[] body = ("{\"data\":{\"result\":[" + (incomplete ? "" : series) + "]}" + (incomplete ? ",\"warnings\":[\"" + warnings + "\"]" : "") + "}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(query.contains(broken) ? 500 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        overview = new MetricsOverview(new MetricsStoreClient(new ObjectMapper(), url + "/api/datasources/proxy/uid/thanos", url, "admin", "pw"));

        answers.put("kube_pod_status_phase", pod("shop-api-65c6d75948-aaaaa", ",\"phase\":\"Running\"", 1) + ","
                + pod("shop-api-65c6d75948-bbbbb", ",\"phase\":\"Pending\"", 1) + "," + pod("shop-db-0", ",\"phase\":\"Running\"", 1));
        answers.put("(container_memory", pod("shop-api-65c6d75948-aaaaa", "", 100) + "," + pod("shop-db-0", "", 50) + "," + pod("finished", "", 9));
        answers.put("sum by (namespace, pod) (rate(container_cpu", pod("shop-api-65c6d75948-aaaaa", "", 0.25));
        answers.put("restarts_total", pod("shop-api-65c6d75948-aaaaa", "", 2.04));
        answers.put("created_by_kind", pod("shop-api-65c6d75948-aaaaa", ",\"created_by_kind\":\"ReplicaSet\",\"created_by_name\":\"shop-api-65c6d75948\"", 1)
                + "," + pod("shop-db-0", ",\"created_by_kind\":\"StatefulSet\",\"created_by_name\":\"shop-db\"", 1));
        String prod = "\"cluster\":\"prod-422c5b94\",\"cluster_id\":\"422c5b94-6370\",\"cluster_name\":\"prod\"";
        String pushed = "\"cluster\":\"cluster-01\",\"cluster_id\":\"438007b9-d7cf\",\"cluster_name\":\"shared\"";
        answers.put("(up == 1)", series(prod, 15) + "," + series(pushed, 6) + "," + series("\"cluster\":\"cluster-01\"", 32));
        answers.put("(kube_node_info)", series(prod, 3) + "," + series(pushed, 1) + "," + series("\"cluster\":\"cluster-01\"", 7));
        answers.put("cluster_name) (kube_pod_info{", series(prod, 3));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String pod(String name, String more, double value) {
        return series("\"namespace\":\"ws-dara\",\"pod\":\"" + name + "\"" + more, value);
    }

    private static String series(String labels, double value) {
        return "{\"metric\":{" + labels + "},\"value\":[1,\"" + value + "\"]}";
    }

    private Map<String, Object> load(String cluster) {
        return overview.load(new MetricsOverview.Request(NS, "ws-dara", cluster, true, true));
    }

    @Test
    @SuppressWarnings("unchecked")
    void addsUpTheRealPodsOfEachWorkload() {
        Map<String, Object> result = load("");

        List<Map<String, Object>> projects = (List<Map<String, Object>>) result.get("projects");
        assertEquals(List.of("shop-api", "shop-db"), projects.stream().map(p -> p.get("name")).toList());
        Map<String, Object> api = projects.get(0);
        assertEquals("ws-dara::shop-api", api.get("id"));
        assertEquals(2, api.get("totalPods"));
        assertEquals(1, api.get("runningPods"));
        assertEquals(1, api.get("pendingPods"));
        assertEquals("PENDING", api.get("status"));
        assertEquals(100L, api.get("memoryBytes"));
        assertEquals(2L, api.get("restartsLastHour"));
        Map<String, Object> all = (Map<String, Object>) result.get("namespaceMetrics");
        assertEquals(3L, all.get("totalPods"));
        assertEquals(150L, all.get("memoryBytes"));
        assertEquals(0.25, all.get("cpuCores"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void showsCustomersOnlyTheirOwnClusters() {
        List<Map<String, Object>> own = (List<Map<String, Object>>) load("").get("clusters");
        assertEquals(List.of("prod-422c5b94"), own.stream().map(c -> c.get("cluster")).toList());
        assertEquals(3, own.get(0).get("nodes"));

        List<Map<String, Object>> admin = (List<Map<String, Object>>) overview.load(
                new MetricsOverview.Request("", "", "", false, false)).get("clusters");
        assertEquals(List.of("cluster-01", "prod-422c5b94", "shared-438007b9"), admin.stream().map(c -> c.get("cluster")).toList());
    }

    @Test
    void asksOnlyAboutTheCallersNamespacesAndTheChosenCluster() {
        load("shared-438007b9");

        for (String query : asked) {
            boolean listsClusters = query.contains("(up == 1)") || query.contains("(kube_node_info)");
            assertTrue(listsClusters || query.contains(NS) || query.contains("service=~\"(httproute-)?(ws-dara)-.*\""), query);
            assertTrue(listsClusters || query.contains("cluster_id=~\"438007b9-.*\"") || query.contains("cluster_name) (kube_pod_info"), query);
        }
        assertTrue(logins.stream().allMatch(login -> login.startsWith("Basic ")));
    }

    @Test
    void asksEverythingAtTheSameTime() {
        delay = 300;
        assertTimeout(Duration.ofSeconds(3), () -> load("")); // one after another would take over 5 seconds
        assertTrue(asked.size() >= 15);
    }

    @Test
    void sharesOneAnswerBetweenPagesThatAskTheSame() {
        load("");
        int first = asked.size();
        load("");
        assertEquals(first, asked.size());
    }

    @Test
    void doesNotTakeAnIncompleteAnswerForAnEmptyOne() {
        warnings = "receive series: deadline exceeded";
        assertThrows(MetricsOverview.UnavailableException.class, () -> load(""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void asksAgainWhenASourceWasAwayForAMoment() {
        warnings = "receive series: deadline exceeded";
        warnTimes = 3;
        assertEquals(3L, ((Map<String, Object>) load("").get("namespaceMetrics")).get("totalPods"));
    }

    @Test
    void saysSoWhenThereIsNoAnswerInsteadOfShowingZeros() {
        broken = "kube_pod_status_phase";
        assertThrows(MetricsOverview.UnavailableException.class, () -> load(""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingExtrasDoNotHideTheRest() {
        broken = "histogram_quantile";
        assertEquals(3L, ((Map<String, Object>) load("").get("namespaceMetrics")).get("totalPods"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void historyOnlyAsksAboutThePodsOfTheProject() {
        Map<String, Object> history = overview.history(new MetricsOverview.HistoryRequest(
                NS, List.of("shop-api", "shop-db", "x\"} or up{a=\"", "Bad Name"), List.of("shop-pg"), "6h"));

        assertEquals(300L, history.get("stepSeconds"));
        assertEquals(3, asked.size());
        for (String query : asked) {
            assertTrue(query.contains(NS + ",pod=~\"(shop-api|shop-db)(-[a-z0-9]{5,10}-[a-z0-9]{5}|-[0-9]+)|(shop-pg)-.+\""), query);
            assertTrue(query.contains("&step=300"), query);
        }
    }

    @Test
    void historyOfAnUnknownProjectIsEmptyInsteadOfEverything() {
        Map<String, Object> history = overview.history(new MetricsOverview.HistoryRequest(NS, List.of(""), List.of(), "1h"));

        assertEquals(List.of(), history.get("cpuCores"));
        assertTrue(asked.isEmpty());
    }

    @Test
    void neverSendsTheGrafanaLoginAnywhereElse() {
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        new MetricsStoreClient(new ObjectMapper(), url, "https://grafana.example", "admin", "pw").ask("up").join();
        assertEquals(List.of("null"), logins);
    }
}

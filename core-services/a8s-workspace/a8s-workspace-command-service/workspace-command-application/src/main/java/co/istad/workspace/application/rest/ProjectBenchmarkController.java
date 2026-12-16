package co.istad.workspace.application.rest;

import co.istad.a8scommonsecurity.util.TenantSecurityUtils;
import co.istad.workspace.domain.aggregate.ProjectAggregate;
import co.istad.workspace.domain.aggregate.WorkspaceAggregate;
import co.istad.workspace.service.port.input.GetProjectUseCase;
import co.istad.workspace.service.port.input.GetWorkspaceUseCase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestTemplate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

@RestController
@RequestMapping("/api/v1/projects/live/{projectId}")
@RequiredArgsConstructor
@Slf4j
public class ProjectBenchmarkController {

    private final GetProjectUseCase getProjectUseCase;
    private final GetWorkspaceUseCase getWorkspaceUseCase;

    @Value("${cluster.service-url:http://localhost:20260}")
    private String clusterServiceUrl;

    @Value("${platform.default-domain:seang.shop}")
    private String defaultPlatformDomain;

    private final RestTemplate restTemplate = new RestTemplate();
    private final Map<UUID, List<BenchmarkRunRecord>> runsByProject = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> routeCheckJobs = new ConcurrentHashMap<>();
    private final ExecutorService benchmarkOrchestrator = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "a8s-benchmark-runner");
        t.setDaemon(true);
        return t;
    });

    public record StartBenchmarkRequest(
            Integer concurrency,
            Integer totalRequests,
            String targetPath,
            String method,
            Map<String, String> headers
    ) {}

    public static class BenchmarkRunRecord {
        public String id;
        public String projectId;
        public volatile String status;
        public int concurrency;
        public int totalRequests;
        public String targetUrl;
        public Double requestsPerSecond;
        public Double timePerRequestMs;
        public Double transferRateKbytes;
        public Integer completeRequests;
        public Integer failedRequests;
        public Double p50LatencyMs;
        public Double p80LatencyMs;
        public Double p95LatencyMs;
        public Double p99LatencyMs;
        public String rawOutput;
        public String errorMessage;
        public String createdAt;
    }

    @GetMapping("/benchmark/runs")
    public ResponseEntity<?> listRuns(
            @PathVariable UUID projectId,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> projectOpt = getProjectUseCase.getProjectById(projectId);
        if (projectOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Project not found."));
        }
        if (!TenantSecurityUtils.canAccessOwner(projectOpt.get().getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }
        List<BenchmarkRunRecord> list = runsByProject.getOrDefault(projectId, List.of());
        synchronized (list) {
            return ResponseEntity.ok(new ArrayList<>(list));
        }
    }

    @GetMapping("/benchmark/runs/{runId}")
    public ResponseEntity<?> getRun(
            @PathVariable UUID projectId,
            @PathVariable String runId,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> projectOpt = getProjectUseCase.getProjectById(projectId);
        if (projectOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Project not found."));
        }
        if (!TenantSecurityUtils.canAccessOwner(projectOpt.get().getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }
        List<BenchmarkRunRecord> list = runsByProject.getOrDefault(projectId, List.of());
        synchronized (list) {
            return list.stream()
                    .filter(r -> runId.equals(r.id))
                    .findFirst()
                    .<ResponseEntity<?>>map(ResponseEntity::ok)
                    .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Benchmark run not found.")));
        }
    }

    @DeleteMapping("/benchmark/runs/{runId}")
    public ResponseEntity<?> deleteRun(
            @PathVariable UUID projectId,
            @PathVariable String runId,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> projectOpt = getProjectUseCase.getProjectById(projectId);
        if (projectOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Project not found."));
        }
        if (!TenantSecurityUtils.canAccessOwner(projectOpt.get().getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }
        List<BenchmarkRunRecord> list = runsByProject.get(projectId);
        if (list != null) {
            synchronized (list) {
                list.removeIf(r -> runId.equals(r.id));
            }
        }
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/benchmark/run")
    public ResponseEntity<?> startRun(
            @PathVariable UUID projectId,
            @RequestBody(required = false) StartBenchmarkRequest request,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> projectOpt = getProjectUseCase.getProjectById(projectId);
        if (projectOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Project not found."));
        }
        ProjectAggregate project = projectOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }

        int concurrency = request != null && request.concurrency() != null
                ? Math.max(1, Math.min(request.concurrency(), 200)) : 10;
        int totalRequests = request != null && request.totalRequests() != null
                ? Math.max(1, Math.min(request.totalRequests(), 10000)) : 100;
        if (concurrency > totalRequests) {
            concurrency = totalRequests;
        }
        String rawPath = request != null && StringUtils.hasText(request.targetPath())
                ? request.targetPath().trim() : "/";
        String normalizedPath = rawPath.startsWith("/") ? rawPath : "/" + rawPath;
        String method = request != null && StringUtils.hasText(request.method())
                ? request.method().trim().toUpperCase(Locale.ROOT) : "GET";
        Map<String, String> customHeaders = request != null && request.headers() != null
                ? new LinkedHashMap<>(request.headers()) : Map.of();

        String baseUrl = resolveProjectBaseUrl(project, authHeader);
        if (!StringUtils.hasText(baseUrl)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "message", "No live deployment URL found for this project yet. Deploy the project first."
            ));
        }

        String targetUrl = baseUrl.replaceAll("/+$", "") + normalizedPath;

        BenchmarkRunRecord record = new BenchmarkRunRecord();
        record.id = UUID.randomUUID().toString();
        record.projectId = projectId.toString();
        record.status = "RUNNING";
        record.concurrency = concurrency;
        record.totalRequests = totalRequests;
        record.targetUrl = targetUrl;
        record.createdAt = Instant.now().toString();

        List<BenchmarkRunRecord> projectRuns = runsByProject.computeIfAbsent(
                projectId, k -> Collections.synchronizedList(new ArrayList<>()));
        synchronized (projectRuns) {
            projectRuns.add(0, record);
            if (projectRuns.size() > 30) {
                projectRuns.subList(30, projectRuns.size()).clear();
            }
        }

        final int finalConcurrency = concurrency;
        final int finalTotalRequests = totalRequests;
        benchmarkOrchestrator.submit(() -> executeLoadTest(record, targetUrl, method, customHeaders, finalConcurrency, finalTotalRequests));

        return ResponseEntity.status(HttpStatus.ACCEPTED).body(record);
    }

    @PostMapping("/route-check")
    public ResponseEntity<?> startRouteCheck(
            @PathVariable UUID projectId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> projectOpt = getProjectUseCase.getProjectById(projectId);
        if (projectOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Project not found."));
        }
        ProjectAggregate project = projectOpt.get();
        if (!TenantSecurityUtils.canAccessOwner(project.getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }

        String baseUrl = resolveProjectBaseUrl(project, authHeader);
        if (!StringUtils.hasText(baseUrl)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                    "message", "No live deployment URL found for this project yet."
            ));
        }

        String jobId = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        Map<String, Object> job = new ConcurrentHashMap<>();
        job.put("jobId", jobId);
        job.put("projectId", projectId.toString());
        job.put("status", "RUNNING");
        job.put("baseUrl", baseUrl);
        job.put("summary", Map.of("discovered", 0, "passed", 0, "failed", 0, "warnings", 0));
        job.put("routes", List.of());
        job.put("createdAt", now);
        job.put("updatedAt", now);
        routeCheckJobs.put(jobId, job);

        benchmarkOrchestrator.submit(() -> executeRouteCheck(job, baseUrl));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(job);
    }

    @GetMapping("/route-check/{jobId}")
    public ResponseEntity<?> getRouteCheckJob(
            @PathVariable UUID projectId,
            @PathVariable String jobId,
            Authentication authentication
    ) {
        Optional<ProjectAggregate> projectOpt = getProjectUseCase.getProjectById(projectId);
        if (projectOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Project not found."));
        }
        if (!TenantSecurityUtils.canAccessOwner(projectOpt.get().getUserUuid(), authentication)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "Forbidden."));
        }
        Map<String, Object> job = routeCheckJobs.get(jobId);
        if (job == null || !projectId.toString().equals(job.get("projectId"))) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "Route check job not found."));
        }
        return ResponseEntity.ok(job);
    }

    private void executeRouteCheck(Map<String, Object> job, String baseUrl) {
        try {
            HttpClient client = buildBenchmarkHttpClient();
            String cleanBase = baseUrl.replaceAll("/+$", "");
            LinkedHashSet<String> candidatePaths = new LinkedHashSet<>(List.of(
                    "/",
                    "/actuator/health",
                    "/swagger-ui/index.html",
                    "/v3/api-docs",
                    "/robots.txt"
            ));

            // Discover internal links from root page if HTML
            try {
                HttpResponse<String> rootResp = client.send(
                        HttpRequest.newBuilder().uri(URI.create(cleanBase + "/")).timeout(Duration.ofSeconds(8)).GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                String body = rootResp.body() != null ? rootResp.body() : "";
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("href=[\"'](/[A-Za-z0-9_./-]*)[\"']").matcher(body);
                while (m.find() && candidatePaths.size() < 15) {
                    String found = m.group(1);
                    if (!found.startsWith("//") && !found.endsWith(".css") && !found.endsWith(".js") && !found.endsWith(".png") && !found.endsWith(".ico")) {
                        candidatePaths.add(found);
                    }
                }
            } catch (Exception ignored) {}

            List<Map<String, Object>> results = new ArrayList<>();
            int passed = 0;
            int failed = 0;
            int warnings = 0;

            for (String path : candidatePaths) {
                long t0 = System.nanoTime();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("path", path);
                row.put("url", cleanBase + path);
                row.put("consoleErrors", List.of());
                try {
                    HttpResponse<String> resp = client.send(
                            HttpRequest.newBuilder().uri(URI.create(cleanBase + path)).timeout(Duration.ofSeconds(10)).GET().build(),
                            HttpResponse.BodyHandlers.ofString()
                    );
                    long durationMs = Math.max(1, (System.nanoTime() - t0) / 1_000_000L);
                    int code = resp.statusCode();
                    boolean ok = code >= 200 && code < 400;
                    row.put("httpStatus", code);
                    row.put("browserOk", ok);
                    row.put("durationMs", durationMs);
                    if (ok) {
                        passed++;
                    } else if (code == 404 && ("/robots.txt".equals(path) || "/".equals(path))) {
                        warnings++;
                        row.put("error", "HTTP " + code + " (endpoint not exposed)");
                    } else {
                        failed++;
                        row.put("error", "HTTP " + code);
                    }
                } catch (Exception ex) {
                    long durationMs = Math.max(1, (System.nanoTime() - t0) / 1_000_000L);
                    failed++;
                    row.put("httpStatus", null);
                    row.put("browserOk", false);
                    row.put("durationMs", durationMs);
                    row.put("error", ex.getMessage());
                }
                results.add(row);
            }

            job.put("routes", results);
            job.put("summary", Map.of(
                    "discovered", results.size(),
                    "passed", passed,
                    "failed", failed,
                    "warnings", warnings
            ));
            job.put("status", "COMPLETED");
            job.put("updatedAt", Instant.now().toString());
        } catch (Exception ex) {
            job.put("status", "FAILED");
            job.put("errorMessage", ex.getMessage());
            job.put("updatedAt", Instant.now().toString());
        }
    }

    private void executeLoadTest(
            BenchmarkRunRecord record,
            String targetUrl,
            String method,
            Map<String, String> customHeaders,
            int concurrency,
            int totalRequests
    ) {
        ExecutorService workers = Executors.newFixedThreadPool(Math.min(concurrency, 64));
        try {
            HttpClient httpClient = buildBenchmarkHttpClient();
            URI uri = URI.create(targetUrl);

            ConcurrentLinkedQueue<Double> latenciesMs = new ConcurrentLinkedQueue<>();
            AtomicInteger completed = new AtomicInteger(0);
            AtomicInteger failed = new AtomicInteger(0);
            AtomicInteger non2xx = new AtomicInteger(0);
            AtomicLong totalBytes = new AtomicLong(0);
            AtomicInteger remaining = new AtomicInteger(totalRequests);

            long wallStartNanos = System.nanoTime();
            CountDownLatch latch = new CountDownLatch(concurrency);

            for (int w = 0; w < concurrency; w++) {
                workers.submit(() -> {
                    try {
                        while (remaining.getAndDecrement() > 0) {
                            long reqStart = System.nanoTime();
                            try {
                                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                                        .uri(uri)
                                        .timeout(Duration.ofSeconds(15))
                                        .method(method, HttpRequest.BodyPublishers.noBody());
                                for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
                                    if (StringUtils.hasText(entry.getKey()) && entry.getValue() != null) {
                                        try {
                                            reqBuilder.header(entry.getKey().trim(), entry.getValue());
                                        } catch (IllegalArgumentException ignored) {}
                                    }
                                }
                                HttpResponse<byte[]> resp = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofByteArray());
                                double elapsedMs = (System.nanoTime() - reqStart) / 1_000_000.0;
                                latenciesMs.add(elapsedMs);
                                completed.incrementAndGet();
                                if (resp.body() != null) {
                                    totalBytes.addAndGet(resp.body().length);
                                }
                                if (resp.statusCode() >= 400) {
                                    non2xx.incrementAndGet();
                                }
                            } catch (Exception reqEx) {
                                double elapsedMs = (System.nanoTime() - reqStart) / 1_000_000.0;
                                latenciesMs.add(elapsedMs);
                                failed.incrementAndGet();
                            }
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }

            latch.await(180, TimeUnit.SECONDS);
            double totalSec = Math.max(0.001, (System.nanoTime() - wallStartNanos) / 1_000_000_000.0);

            List<Double> sorted = new ArrayList<>(latenciesMs);
            Collections.sort(sorted);

            int okCount = completed.get();
            int failCount = failed.get();
            double rps = okCount / totalSec;
            double avgMs = sorted.isEmpty() ? 0.0
                    : sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            double transferKbps = (totalBytes.get() / 1024.0) / totalSec;

            double p50 = percentile(sorted, 50);
            double p80 = percentile(sorted, 80);
            double p95 = percentile(sorted, 95);
            double p99 = percentile(sorted, 99);

            record.completeRequests = okCount;
            record.failedRequests = failCount;
            record.requestsPerSecond = round2(rps);
            record.timePerRequestMs = round2(avgMs);
            record.transferRateKbytes = round2(transferKbps);
            record.p50LatencyMs = round2(p50);
            record.p80LatencyMs = round2(p80);
            record.p95LatencyMs = round2(p95);
            record.p99LatencyMs = round2(p99);
            record.rawOutput = String.format(
                    Locale.ROOT,
                    "A8S HTTP Load Benchmark Engine (ab-compatible)\n"
                            + "Target URL:             %s\n"
                            + "HTTP Method:            %s\n"
                            + "Concurrency Level:      %d\n"
                            + "Time taken for tests:   %.3f seconds\n"
                            + "Complete requests:      %d\n"
                            + "Failed requests:        %d\n"
                            + "Non-2xx responses:      %d\n"
                            + "Total transferred:      %d bytes\n"
                            + "Requests per second:    %.2f [#/sec] (mean)\n"
                            + "Time per request:       %.2f [ms] (mean)\n"
                            + "Transfer rate:          %.2f [Kbytes/sec] received\n\n"
                            + "Percentage of the requests served within a certain time (ms)\n"
                            + "  50%%   %.2f\n"
                            + "  80%%   %.2f\n"
                            + "  95%%   %.2f\n"
                            + "  99%%   %.2f\n",
                    targetUrl, method, concurrency, totalSec,
                    okCount, failCount, non2xx.get(), totalBytes.get(),
                    rps, avgMs, transferKbps, p50, p80, p95, p99
            );
            record.status = (okCount == 0 && failCount > 0) ? "FAILED" : "COMPLETED";
            if ("FAILED".equals(record.status)) {
                record.errorMessage = "All " + failCount + " requests failed to reach " + targetUrl;
            }
        } catch (Exception ex) {
            log.warn("Benchmark run {} failed for project {}: {}", record.id, record.projectId, ex.getMessage());
            record.status = "FAILED";
            record.errorMessage = ex.getMessage();
        } finally {
            workers.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private String resolveProjectBaseUrl(ProjectAggregate project, String authHeader) {
        WorkspaceAggregate workspace = project.getWorkspaceId() != null
                ? getWorkspaceUseCase.getWorkspaceById(project.getWorkspaceId()).orElse(null)
                : null;
        String workspaceNamespace = workspace != null ? workspace.getNamespace() : null;

        // 1. Prefer live Kubernetes Ingress host from a8s-cluster
        if (StringUtils.hasText(workspaceNamespace)) {
            try {
                HttpHeaders headers = new HttpHeaders();
                if (StringUtils.hasText(authHeader)) {
                    headers.set(HttpHeaders.AUTHORIZATION, authHeader);
                }
                String url = clusterServiceUrl.replaceAll("/+$", "")
                        + "/api/v1/clusters/namespace-readiness?namespace="
                        + java.net.URLEncoder.encode(workspaceNamespace.trim(), java.nio.charset.StandardCharsets.UTF_8);
                ResponseEntity<Map> resp = restTemplate.exchange(
                        url, HttpMethod.GET, new HttpEntity<>(headers), Map.class);
                Map<String, Object> payload = resp.getBody();
                if (payload != null && payload.get("ingresses") instanceof List<?> ingList) {
                    for (Object item : ingList) {
                        if (item instanceof Map<?, ?> m && m.get("hosts") instanceof String hosts
                                && StringUtils.hasText(hosts) && !"*".equals(hosts.trim())) {
                            String firstHost = hosts.split(",")[0].trim();
                            if (StringUtils.hasText(firstHost)) {
                                return "https://" + firstHost;
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("Could not resolve live ingress host for benchmark: {}", ex.getMessage());
            }
        }

        // 2. Fallback to persisted deployUrl
        if (StringUtils.hasText(project.getDeployUrl())) {
            String d = project.getDeployUrl().trim();
            return d.startsWith("http://") || d.startsWith("https://") ? d : "https://" + d;
        }
        return null;
    }

    private static HttpClient buildBenchmarkHttpClient() {
        try {
            TrustManager[] trustAll = new TrustManager[]{
                    new X509TrustManager() {
                        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                        public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                        public void checkServerTrusted(X509Certificate[] certs, String authType) {}
                    }
            };
            SSLContext ssl = SSLContext.getInstance("TLS");
            ssl.init(null, trustAll, new SecureRandom());
            return HttpClient.newBuilder()
                    .sslContext(ssl)
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
        } catch (Exception ex) {
            return HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
        }
    }

    private static double percentile(List<Double> sorted, int pct) {
        if (sorted.isEmpty()) return 0.0;
        int idx = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(idx);
    }

    private static double round2(double val) {
        return Math.round(val * 100.0) / 100.0;
    }
}

package co.istad.security.infrastructure.scanners.adapter;

import co.istad.security.service.port.output.SecurityReportEnginePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hexagonal Outbound Adapter connecting A8S to DefectDojo REST API v2.
 * All upstream brand names are white-labeled and every finding read/mutation
 * is strictly validated against the caller's authorized workspace Product.
 */
@Slf4j
@Component
public class DefectDojoSecurityReportAdapter implements SecurityReportEnginePort {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {};
    private static final long CACHE_TTL_MS = 60_000L;

    private record CachedList(List<Map<String, Object>> items, long expiresAtMs) {}

    private final ConcurrentHashMap<String, CachedList> paginatedCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> inFlightLocks = new ConcurrentHashMap<>();

    private final RestClient restClient;
    private final String baseUrl;
    private final String token;

    public DefectDojoSecurityReportAdapter(
            @Value("${a8s.security-report.base-url:https://defectdojo-production.seang.shop}") String baseUrl,
            @Value("${a8s.security-report.token:}") String token,
            @Value("${a8s.security-report.timeout-seconds:30}") int timeoutSeconds
    ) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.token = token == null ? "" : token.trim();

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        int timeoutMs = Math.max(5, timeoutSeconds) * 1000;
        factory.setConnectTimeout(Duration.ofMillis(timeoutMs));
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));

        RestClient.Builder builder = RestClient.builder()
                .baseUrl(this.baseUrl)
                .requestFactory(factory)
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);

        if (StringUtils.hasText(this.token)) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Token " + this.token);
        }

        this.restClient = builder.build();
    }

    @Override
    public Map<String, Object> getOverview(String productName, String fallbackProjectName) {
        if (!StringUtils.hasText(token)) {
            return unconfiguredPayload("Security Report Engine token is not configured.");
        }

        Optional<Map<String, Object>> productOpt = resolveProduct(productName, fallbackProjectName);
        if (productOpt.isEmpty()) {
            return emptyOverviewPayload(productName, fallbackProjectName);
        }

        Map<String, Object> product = productOpt.get();
        long productId = toLong(product.get("id"));
        List<Map<String, Object>> engagements = fetchAllPaginated("/api/v2/engagements/", Map.of("product", String.valueOf(productId)), 200);
        List<Map<String, Object>> findings = fetchAllPaginated("/api/v2/findings/", Map.of("test__engagement__product", String.valueOf(productId)), 500);

        Map<Long, String> engagementServiceMap = buildEngagementServiceMap(engagements);

        int critical = 0;
        int high = 0;
        int medium = 0;
        int low = 0;
        int info = 0;
        int activeCount = 0;
        int mitigatedCount = 0;
        int riskAcceptedCount = 0;
        int falsePositiveCount = 0;
        int slaBreachedCount = 0;
        int openedLast7Days = 0;
        int closedLast7Days = 0;
        int acceptedLast7Days = 0;
        int fixAvailableCount = 0;

        LocalDate sevenDaysAgo = LocalDate.now(ZoneOffset.UTC).minusDays(7);
        Map<String, Map<String, Integer>> monthlyBuckets = new TreeMap<>();
        Map<String, Map<String, Object>> serviceBuckets = new LinkedHashMap<>();

        for (Map<String, Object> f : findings) {
            String sev = normalizeSeverity(asString(f.get("severity")));
            boolean active = toBool(f.get("active"));
            boolean mitigated = toBool(f.get("is_mitigated"));
            boolean riskAccepted = toBool(f.get("risk_accepted"));
            boolean falsePositive = toBool(f.get("false_p"));
            boolean duplicate = toBool(f.get("duplicate"));
            if (duplicate) {
                continue;
            }

            if (active && !mitigated && !falsePositive && !riskAccepted) {
                activeCount++;
                switch (sev) {
                    case "Critical" -> critical++;
                    case "High" -> high++;
                    case "Medium" -> medium++;
                    case "Low" -> low++;
                    default -> info++;
                }
                if (isSlaBreached(f)) {
                    slaBreachedCount++;
                }
                if (hasFixAvailable(f)) {
                    fixAvailableCount++;
                }
            }
            if (mitigated) {
                mitigatedCount++;
            }
            if (riskAccepted) {
                riskAcceptedCount++;
            }
            if (falsePositive) {
                falsePositiveCount++;
            }

            LocalDate createdDate = parseLocalDate(asString(f.get("date")));
            if (createdDate != null) {
                if (!createdDate.isBefore(sevenDaysAgo) && active) {
                    openedLast7Days++;
                }
                String monthKey = YearMonth.from(createdDate).toString();
                Map<String, Integer> bucket = monthlyBuckets.computeIfAbsent(monthKey, k -> {
                    Map<String, Integer> m = new LinkedHashMap<>();
                    m.put("critical", 0);
                    m.put("high", 0);
                    m.put("medium", 0);
                    m.put("low", 0);
                    return m;
                });
                String lowerSev = sev.toLowerCase(Locale.ROOT);
                if (bucket.containsKey(lowerSev)) {
                    bucket.put(lowerSev, bucket.get(lowerSev) + 1);
                }
            }

            LocalDate mitigatedDate = parseLocalDate(asString(f.get("mitigated")));
            if (mitigated && mitigatedDate != null && !mitigatedDate.isBefore(sevenDaysAgo)) {
                closedLast7Days++;
            }
            if (riskAccepted && createdDate != null && !createdDate.isBefore(sevenDaysAgo)) {
                acceptedLast7Days++;
            }

            String serviceName = resolveServiceNameForFinding(f, engagementServiceMap);
            Map<String, Object> svc = serviceBuckets.computeIfAbsent(serviceName, k -> {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("serviceName", k);
                row.put("critical", 0);
                row.put("high", 0);
                row.put("medium", 0);
                row.put("low", 0);
                row.put("active", 0);
                row.put("mitigated", 0);
                row.put("slaBreached", 0);
                return row;
            });
            if (active && !mitigated && !falsePositive && !riskAccepted) {
                svc.put("active", toInt(svc.get("active")) + 1);
                String lower = sev.toLowerCase(Locale.ROOT);
                if (svc.containsKey(lower)) {
                    svc.put(lower, toInt(svc.get(lower)) + 1);
                }
                if (isSlaBreached(f)) {
                    svc.put("slaBreached", toInt(svc.get("slaBreached")) + 1);
                }
            } else if (mitigated) {
                svc.put("mitigated", toInt(svc.get("mitigated")) + 1);
            }
        }

        // Compute per-service grade
        List<Map<String, Object>> services = new ArrayList<>();
        for (Map<String, Object> svc : serviceBuckets.values()) {
            svc.put("grade", computeGrade(
                    toInt(svc.get("critical")),
                    toInt(svc.get("high")),
                    toInt(svc.get("medium")),
                    toInt(svc.get("low"))
            ));
            services.add(svc);
        }
        services.sort((a, b) -> {
            int c = Integer.compare(toInt(b.get("critical")), toInt(a.get("critical")));
            if (c != 0) return c;
            int h = Integer.compare(toInt(b.get("high")), toInt(a.get("high")));
            if (h != 0) return h;
            return Integer.compare(toInt(b.get("active")), toInt(a.get("active")));
        });

        List<Map<String, Object>> monthlyTrend = new ArrayList<>();
        for (Map.Entry<String, Map<String, Integer>> entry : monthlyBuckets.entrySet()) {
            Map<String, Object> point = new LinkedHashMap<>();
            point.put("month", entry.getKey());
            point.putAll(entry.getValue());
            monthlyTrend.add(point);
        }
        if (monthlyTrend.size() > 6) {
            monthlyTrend = monthlyTrend.subList(monthlyTrend.size() - 6, monthlyTrend.size());
        }

        String grade = computeGrade(critical, high, medium, low);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", true);
        result.put("hasData", !engagements.isEmpty() || !findings.isEmpty());
        result.put("productId", productId);
        result.put("productName", whiteLabel(asString(product.get("name"))));
        result.put("grade", grade);
        result.put("activeEngagements", engagements.size());
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("critical", critical);
        summary.put("high", high);
        summary.put("medium", medium);
        summary.put("low", low);
        summary.put("info", info);
        summary.put("active", activeCount);
        summary.put("mitigated", mitigatedCount);
        summary.put("riskAccepted", riskAcceptedCount);
        summary.put("falsePositive", falsePositiveCount);
        summary.put("slaBreached", slaBreachedCount);
        summary.put("fixAvailable", fixAvailableCount);
        result.put("summary", summary);
        result.put("last7Days", Map.of(
                "opened", openedLast7Days,
                "closed", closedLast7Days,
                "riskAccepted", acceptedLast7Days
        ));
        result.put("monthlyTrend", monthlyTrend);
        result.put("services", services);
        result.put("lastUpdatedAt", Instant.now().toString());
        return result;
    }

    @Override
    public Map<String, Object> searchFindings(
            String productName,
            String fallbackProjectName,
            String severity,
            String status,
            String service,
            String version,
            Boolean slaBreached,
            Boolean hasFix,
            String query,
            int page,
            int pageSize
    ) {
        if (!StringUtils.hasText(token)) {
            return unconfiguredPayload("Security Report Engine token is not configured.");
        }

        Optional<Map<String, Object>> productOpt = resolveProduct(productName, fallbackProjectName);
        if (productOpt.isEmpty()) {
            return Map.of(
                    "configured", true,
                    "hasData", false,
                    "total", 0,
                    "page", page,
                    "pageSize", pageSize,
                    "findings", List.of(),
                    "facets", emptyFacets()
            );
        }

        long productId = toLong(productOpt.get().get("id"));
        List<Map<String, Object>> engagements = fetchAllPaginated("/api/v2/engagements/", Map.of("product", String.valueOf(productId)), 200);
        Map<Long, String> engagementServiceMap = buildEngagementServiceMap(engagements);
        List<Map<String, Object>> tests = fetchAllPaginated("/api/v2/tests/", Map.of("engagement__product", String.valueOf(productId)), 200);
        Map<Long, String> testVersionMap = buildTestVersionMap(tests, engagements);
        List<Map<String, Object>> rawFindings = fetchAllPaginated("/api/v2/findings/", Map.of("test__engagement__product", String.valueOf(productId)), 500);

        Map<String, Integer> severityFacet = new LinkedHashMap<>();
        severityFacet.put("Critical", 0);
        severityFacet.put("High", 0);
        severityFacet.put("Medium", 0);
        severityFacet.put("Low", 0);
        severityFacet.put("Info", 0);

        Map<String, Integer> statusFacet = new LinkedHashMap<>();
        statusFacet.put("ACTIVE", 0);
        statusFacet.put("VERIFIED", 0);
        statusFacet.put("MITIGATED", 0);
        statusFacet.put("FALSE_POSITIVE", 0);
        statusFacet.put("RISK_ACCEPTED", 0);

        Map<String, Integer> serviceFacet = new TreeMap<>();
        Map<String, Integer> versionFacet = new LinkedHashMap<>();

        List<Map<String, Object>> filtered = new ArrayList<>();
        String qLower = query == null ? "" : query.toLowerCase(Locale.ROOT).trim();

        for (Map<String, Object> f : rawFindings) {
            if (toBool(f.get("duplicate"))) {
                continue;
            }
            Map<String, Object> normalized = normalizeFindingSummary(f, engagementServiceMap);
            long testId = toLong(f.get("test"));
            String fVersion = testVersionMap.getOrDefault(testId, "");
            if (StringUtils.hasText(fVersion)) {
                normalized.put("versionLabel", fVersion);
                versionFacet.merge(fVersion, 1, Integer::sum);
            }

            String fSev = asString(normalized.get("severity"));
            String fStatus = asString(normalized.get("status"));
            String fService = asString(normalized.get("serviceName"));
            boolean fBreached = toBool(normalized.get("slaBreached"));
            boolean fHasFix = StringUtils.hasText(asString(normalized.get("fixVersion")));

            severityFacet.computeIfPresent(fSev, (k, v) -> v + 1);
            statusFacet.computeIfPresent(fStatus, (k, v) -> v + 1);
            serviceFacet.merge(fService, 1, Integer::sum);

            if (StringUtils.hasText(version) && !version.equalsIgnoreCase(fVersion)) {
                continue;
            }
            if (StringUtils.hasText(severity) && !severity.equalsIgnoreCase(fSev)) {
                continue;
            }
            if (StringUtils.hasText(status) && !status.equalsIgnoreCase(fStatus)) {
                continue;
            }
            if (StringUtils.hasText(service) && !service.equalsIgnoreCase(fService)) {
                continue;
            }
            if (Boolean.TRUE.equals(slaBreached) && !fBreached) {
                continue;
            }
            if (Boolean.TRUE.equals(hasFix) && !fHasFix) {
                continue;
            }
            if (StringUtils.hasText(qLower)) {
                String haystack = (
                        asString(normalized.get("title")) + " " +
                        asString(normalized.get("cve")) + " " +
                        asString(normalized.get("componentName")) + " " +
                        asString(normalized.get("filePath")) + " " +
                        fService + " " +
                        fVersion
                ).toLowerCase(Locale.ROOT);
                if (!haystack.contains(qLower)) {
                    continue;
                }
            }
            filtered.add(normalized);
        }

        filtered.sort((a, b) -> {
            int s = Integer.compare(severityRank(asString(b.get("severity"))), severityRank(asString(a.get("severity"))));
            if (s != 0) return s;
            return Long.compare(toLong(b.get("id")), toLong(a.get("id")));
        });

        int total = filtered.size();
        int fromIdx = Math.min(total, (page - 1) * pageSize);
        int toIdx = Math.min(total, fromIdx + pageSize);
        List<Map<String, Object>> pageItems = filtered.subList(fromIdx, toIdx);

        Map<String, Object> facets = new LinkedHashMap<>();
        facets.put("severities", severityFacet);
        facets.put("statuses", statusFacet);
        facets.put("services", serviceFacet);
        facets.put("versions", versionFacet);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", true);
        result.put("hasData", !rawFindings.isEmpty());
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        result.put("findings", pageItems);
        result.put("facets", facets);
        return result;
    }

    @Override
    public Map<String, Object> getFindingDetail(String productName, String fallbackProjectName, long findingId) {
        if (!StringUtils.hasText(token)) {
            return unconfiguredPayload("Security Report Engine token is not configured.");
        }

        long productId = requireAuthorizedProductId(productName, fallbackProjectName);
        Map<String, Object> raw = fetchAndVerifyFindingOwnership(productId, findingId);

        List<Map<String, Object>> engagements = fetchAllPaginated("/api/v2/engagements/", Map.of("product", String.valueOf(productId)), 200);
        Map<Long, String> engagementServiceMap = buildEngagementServiceMap(engagements);

        Map<String, Object> detail = normalizeFindingSummary(raw, engagementServiceMap);
        detail.put("description", whiteLabel(asString(raw.get("description"))));
        detail.put("impact", whiteLabel(asString(raw.get("impact"))));
        detail.put("mitigation", whiteLabel(asString(raw.get("mitigation"))));
        detail.put("references", whiteLabel(asString(raw.get("references"))));
        detail.put("cvssv3", asString(raw.get("cvssv3")));
        detail.put("cvssv3Score", raw.get("cvssv3_score"));
        detail.put("cwe", raw.get("cwe"));
        detail.put("line", raw.get("line"));
        detail.put("stepsToReproduce", whiteLabel(asString(raw.get("steps_to_reproduce"))));
        detail.put("notes", normalizeNotes(raw.get("notes")));
        return detail;
    }

    @Override
    public Map<String, Object> getDependencies(String productName, String fallbackProjectName) {
        if (!StringUtils.hasText(token)) {
            return unconfiguredPayload("Security Report Engine token is not configured.");
        }

        Optional<Map<String, Object>> productOpt = resolveProduct(productName, fallbackProjectName);
        if (productOpt.isEmpty()) {
            return Map.of("configured", true, "hasData", false, "dependencies", List.of(), "totalPackages", 0);
        }

        long productId = toLong(productOpt.get().get("id"));
        List<Map<String, Object>> engagements = fetchAllPaginated("/api/v2/engagements/", Map.of("product", String.valueOf(productId)), 200);
        Map<Long, String> engagementServiceMap = buildEngagementServiceMap(engagements);
        List<Map<String, Object>> rawFindings = fetchAllPaginated("/api/v2/findings/", Map.of("test__engagement__product", String.valueOf(productId)), 500);

        Map<String, Map<String, Object>> byPkg = new LinkedHashMap<>();

        for (Map<String, Object> f : rawFindings) {
            if (toBool(f.get("duplicate")) || toBool(f.get("is_mitigated")) || toBool(f.get("false_p"))) {
                continue;
            }
            String compName = asString(f.get("component_name")).trim();
            if (!StringUtils.hasText(compName)) {
                continue;
            }
            String compVersion = asString(f.get("component_version")).trim();
            String key = compName + "@" + (compVersion.isEmpty() ? "unknown" : compVersion);
            String sev = normalizeSeverity(asString(f.get("severity")));
            String serviceName = resolveServiceNameForFinding(f, engagementServiceMap);
            String fixVersion = extractFixVersion(f);

            Map<String, Object> row = byPkg.computeIfAbsent(key, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("componentName", compName);
                m.put("componentVersion", compVersion.isEmpty() ? "—" : compVersion);
                m.put("fixVersion", "");
                m.put("critical", 0);
                m.put("high", 0);
                m.put("medium", 0);
                m.put("low", 0);
                m.put("total", 0);
                m.put("services", new LinkedHashSet<String>());
                m.put("cves", new LinkedHashSet<String>());
                return m;
            });

            row.put("total", toInt(row.get("total")) + 1);
            String lower = sev.toLowerCase(Locale.ROOT);
            if (row.containsKey(lower)) {
                row.put(lower, toInt(row.get(lower)) + 1);
            }
            if (StringUtils.hasText(fixVersion) && !StringUtils.hasText(asString(row.get("fixVersion")))) {
                row.put("fixVersion", fixVersion);
            }
            @SuppressWarnings("unchecked")
            Set<String> svcs = (Set<String>) row.get("services");
            svcs.add(serviceName);

            String cve = extractCve(f);
            if (StringUtils.hasText(cve)) {
                @SuppressWarnings("unchecked")
                Set<String> cves = (Set<String>) row.get("cves");
                cves.add(cve);
            }
        }

        List<Map<String, Object>> dependencies = new ArrayList<>();
        for (Map<String, Object> row : byPkg.values()) {
            @SuppressWarnings("unchecked")
            Set<String> svcs = (Set<String>) row.get("services");
            @SuppressWarnings("unchecked")
            Set<String> cves = (Set<String>) row.get("cves");
            row.put("services", new ArrayList<>(svcs));
            row.put("cves", new ArrayList<>(cves));
            dependencies.add(row);
        }

        dependencies.sort((a, b) -> {
            int c = Integer.compare(toInt(b.get("critical")), toInt(a.get("critical")));
            if (c != 0) return c;
            int h = Integer.compare(toInt(b.get("high")), toInt(a.get("high")));
            if (h != 0) return h;
            return Integer.compare(toInt(b.get("total")), toInt(a.get("total")));
        });

        return Map.of(
                "configured", true,
                "hasData", !dependencies.isEmpty(),
                "totalPackages", dependencies.size(),
                "dependencies", dependencies
        );
    }

    @Override
    public Map<String, Object> getScanHistory(String productName, String fallbackProjectName) {
        if (!StringUtils.hasText(token)) {
            return unconfiguredPayload("Security Report Engine token is not configured.");
        }

        Optional<Map<String, Object>> productOpt = resolveProduct(productName, fallbackProjectName);
        if (productOpt.isEmpty()) {
            return Map.of("configured", true, "hasData", false, "scans", List.of());
        }

        long productId = toLong(productOpt.get().get("id"));
        List<Map<String, Object>> engagements = fetchAllPaginated("/api/v2/engagements/", Map.of("product", String.valueOf(productId)), 200);
        Map<Long, String> engagementServiceMap = buildEngagementServiceMap(engagements);

        List<Map<String, Object>> tests = fetchAllPaginated("/api/v2/tests/", Map.of("engagement__product", String.valueOf(productId)), 200);
        List<Map<String, Object>> scans = new ArrayList<>();

        for (Map<String, Object> t : tests) {
            long testId = toLong(t.get("id"));
            long engId = toLong(t.get("engagement"));
            String serviceName = engagementServiceMap.getOrDefault(engId, extractServiceFromTitle(asString(t.get("title"))));

            int createdDelta = 0;
            int closedDelta = 0;
            int reactivatedDelta = 0;
            String latestImportTime = asString(t.get("updated"));

            try {
                List<Map<String, Object>> imports = fetchAllPaginated("/api/v2/test_imports/", Map.of("test", String.valueOf(testId)), 5);
                if (!imports.isEmpty()) {
                    Map<String, Object> latest = imports.get(imports.size() - 1);
                    latestImportTime = StringUtils.hasText(asString(latest.get("created")))
                            ? asString(latest.get("created"))
                            : latestImportTime;
                    Object actionsObj = latest.get("test_import_finding_action_set");
                    if (actionsObj instanceof List<?> actions) {
                        for (Object item : actions) {
                            if (item instanceof Map<?, ?> act) {
                                String actionCode = String.valueOf(act.get("action"));
                                if ("N".equalsIgnoreCase(actionCode)) createdDelta++;
                                else if ("C".equalsIgnoreCase(actionCode)) closedDelta++;
                                else if ("R".equalsIgnoreCase(actionCode)) reactivatedDelta++;
                            }
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("Could not load test_imports for test {}: {}", testId, ex.getMessage());
            }

            Map<String, Object> scan = new LinkedHashMap<>();
            scan.put("id", testId);
            scan.put("serviceName", serviceName);
            scan.put("title", whiteLabel(asString(t.get("title"))));
            scan.put("version", asString(t.get("version")));
            scan.put("buildId", asString(t.get("build_id")));
            scan.put("commitHash", asString(t.get("commit_hash")));
            scan.put("scannedAt", StringUtils.hasText(latestImportTime) ? latestImportTime : asString(t.get("target_start")));
            scan.put("createdCount", createdDelta);
            scan.put("closedCount", closedDelta);
            scan.put("reactivatedCount", reactivatedDelta);
            scans.add(scan);
        }

        scans.sort((a, b) -> asString(b.get("scannedAt")).compareTo(asString(a.get("scannedAt"))));

        return Map.of(
                "configured", true,
                "hasData", !scans.isEmpty(),
                "scans", scans
        );
    }

    @Override
    public Map<String, Object> listRiskAcceptances(String productName, String fallbackProjectName) {
        if (!StringUtils.hasText(token)) {
            return unconfiguredPayload("Security Report Engine token is not configured.");
        }

        Optional<Map<String, Object>> productOpt = resolveProduct(productName, fallbackProjectName);
        if (productOpt.isEmpty()) {
            return Map.of("configured", true, "hasData", false, "riskAcceptances", List.of());
        }

        long productId = toLong(productOpt.get().get("id"));
        List<Map<String, Object>> engagements = fetchAllPaginated("/api/v2/engagements/", Map.of("product", String.valueOf(productId)), 200);
        Set<Long> productEngagementIds = new HashSet<>();
        Map<Long, String> engagementServiceMap = buildEngagementServiceMap(engagements);
        for (Map<String, Object> e : engagements) {
            productEngagementIds.add(toLong(e.get("id")));
        }

        List<Map<String, Object>> rawAcceptances = fetchAllPaginated("/api/v2/risk_acceptances/", Map.of(), 200);
        List<Map<String, Object>> items = new ArrayList<>();

        for (Map<String, Object> ra : rawAcceptances) {
            Object engObj = ra.get("engagement");
            long engId = toLong(engObj);
            if (engId > 0 && !productEngagementIds.contains(engId)) {
                continue;
            }
            if (engId == 0) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", toLong(ra.get("id")));
            row.put("name", whiteLabel(asString(ra.get("name"))));
            row.put("serviceName", engagementServiceMap.getOrDefault(engId, "workspace"));
            row.put("decisionDetails", whiteLabel(asString(ra.get("decision_details"))));
            row.put("recommendationDetails", whiteLabel(asString(ra.get("recommendation_details"))));
            row.put("created", asString(ra.get("created")));
            row.put("expirationDate", asString(ra.get("expiration_date")));
            row.put("reactivateExpired", toBool(ra.get("reactivate_expired")));
            Object acceptedFindings = ra.get("accepted_findings");
            int findingCount = acceptedFindings instanceof List<?> list ? list.size() : 0;
            row.put("findingCount", findingCount);
            items.add(row);
        }

        return Map.of(
                "configured", true,
                "hasData", !items.isEmpty(),
                "riskAcceptances", items
        );
    }

    @Override
    public Map<String, Object> triageFinding(
            String productName,
            String fallbackProjectName,
            long findingId,
            String action,
            String comment,
            String actor
    ) {
        long productId = requireAuthorizedProductId(productName, fallbackProjectName);
        fetchAndVerifyFindingOwnership(productId, findingId);

        Map<String, Object> patch = new LinkedHashMap<>();
        String normalizedAction = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        switch (normalizedAction) {
            case "verify" -> {
                patch.put("active", true);
                patch.put("verified", true);
                patch.put("false_p", false);
                patch.put("is_mitigated", false);
            }
            case "mitigate" -> {
                patch.put("active", false);
                patch.put("is_mitigated", true);
                patch.put("false_p", false);
            }
            case "false_positive" -> {
                patch.put("active", false);
                patch.put("false_p", true);
                patch.put("verified", false);
            }
            case "reopen" -> {
                patch.put("active", true);
                patch.put("is_mitigated", false);
                patch.put("false_p", false);
                patch.put("risk_accepted", false);
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported triage action: " + action);
        }

        patchJson("/api/v2/findings/" + findingId + "/", patch);

        if (StringUtils.hasText(comment)) {
            String noteText = StringUtils.hasText(actor)
                    ? "[" + actor + " · " + normalizedAction.toUpperCase(Locale.ROOT) + "] " + comment
                    : "[" + normalizedAction.toUpperCase(Locale.ROOT) + "] " + comment;
            postJson("/api/v2/findings/" + findingId + "/notes/", Map.of("entry", noteText));
        }

        return getFindingDetail(productName, fallbackProjectName, findingId);
    }

    @Override
    public Map<String, Object> acceptRisk(
            String productName,
            String fallbackProjectName,
            long findingId,
            String justification,
            int expirationDays,
            String actor
    ) {
        long productId = requireAuthorizedProductId(productName, fallbackProjectName);
        Map<String, Object> finding = fetchAndVerifyFindingOwnership(productId, findingId);

        long testId = toLong(finding.get("test"));
        Map<String, Object> test = getJson("/api/v2/tests/" + testId + "/");
        long engagementId = toLong(test.get("engagement"));

        String expiryDate = LocalDate.now(ZoneOffset.UTC)
                .plusDays(expirationDays)
                .format(DateTimeFormatter.ISO_LOCAL_DATE) + "T23:59:59Z";

        String reason = StringUtils.hasText(justification)
                ? justification
                : "Risk accepted via A8S Security Report";
        if (StringUtils.hasText(actor)) {
            reason = "[" + actor + "] " + reason;
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", "A8S Risk Acceptance - Finding #" + findingId);
        body.put("decision_details", reason);
        body.put("recommendation", "A");
        body.put("decision", "A");
        body.put("expiration_date", expiryDate);
        body.put("reactivate_expired", true);
        body.put("accepted_findings", List.of(findingId));

        try {
            postJson("/api/v2/engagements/" + engagementId + "/accept_risks/", List.of(body));
        } catch (Exception ex) {
            // Fallback: mark risk_accepted on finding directly + record audit note
            log.warn("Engagement accept_risks endpoint returned error ({}), falling back to finding patch", ex.getMessage());
            patchJson("/api/v2/findings/" + findingId + "/", Map.of(
                    "active", false,
                    "risk_accepted", true
            ));
            postJson("/api/v2/findings/" + findingId + "/notes/", Map.of(
                    "entry", "[RISK ACCEPTED until " + expiryDate.substring(0, 10) + "] " + reason
            ));
        }

        return getFindingDetail(productName, fallbackProjectName, findingId);
    }

    @Override
    public Map<String, Object> addNote(
            String productName,
            String fallbackProjectName,
            long findingId,
            String text,
            String actor
    ) {
        if (!StringUtils.hasText(text)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Note text is required.");
        }
        long productId = requireAuthorizedProductId(productName, fallbackProjectName);
        fetchAndVerifyFindingOwnership(productId, findingId);

        String entry = StringUtils.hasText(actor) ? "[" + actor + "] " + text : text;
        postJson("/api/v2/findings/" + findingId + "/notes/", Map.of("entry", entry));
        return getFindingDetail(productName, fallbackProjectName, findingId);
    }

    @Override
    public Map<String, Object> deleteProjectProduct(String productName, String fallbackProjectName) {
        if (!StringUtils.hasText(token) || !StringUtils.hasText(fallbackProjectName)) {
            return Map.of("deleted", false, "reason", "Not configured or project name missing.");
        }
        String workspaceNs = "";
        if (StringUtils.hasText(productName)) {
            workspaceNs = productName.trim();
            if (workspaceNs.startsWith("Workspace - ")) {
                workspaceNs = workspaceNs.substring("Workspace - ".length()).trim();
            }
        }
        List<String> projectScopedCandidates = new ArrayList<>();
        String proj = fallbackProjectName.trim();
        if (StringUtils.hasText(workspaceNs) && !proj.equalsIgnoreCase(workspaceNs)) {
            projectScopedCandidates.add(workspaceNs + "-" + proj);
        }
        projectScopedCandidates.add(proj);

        for (String candidate : projectScopedCandidates) {
            if (candidate.startsWith("Workspace - ")) continue;
            List<Map<String, Object>> exact = fetchAllPaginated("/api/v2/products/", Map.of("name_exact", candidate), 5);
            if (!exact.isEmpty()) {
                long productId = toLong(exact.get(0).get("id"));
                String matchedName = asString(exact.get(0).get("name"));
                if (productId > 0 && !matchedName.startsWith("Workspace - ")) {
                    try {
                        restClient.delete()
                                .uri("/api/v2/products/" + productId + "/")
                                .retrieve()
                                .toBodilessEntity();
                        paginatedCache.clear();
                        log.info("Deleted project-scoped Security Report product '{}' (id={})", matchedName, productId);
                        return Map.of("deleted", true, "productName", matchedName, "productId", productId);
                    } catch (Exception ex) {
                        log.warn("Failed to delete Security Report product '{}' (id={}): {}", matchedName, productId, ex.getMessage());
                        return Map.of("deleted", false, "productName", matchedName, "error", ex.getMessage());
                    }
                }
            }
        }
        return Map.of("deleted", false, "reason", "No project-scoped security report product found.");
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Multi-tenant Product & Finding ownership helpers
    // ─────────────────────────────────────────────────────────────────────────

    private long requireAuthorizedProductId(String productName, String fallbackProjectName) {
        Optional<Map<String, Object>> productOpt = resolveProduct(productName, fallbackProjectName);
        if (productOpt.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No security report product found for this workspace.");
        }
        return toLong(productOpt.get().get("id"));
    }

    private Optional<Map<String, Object>> resolveProduct(String productName, String fallbackProjectName) {
        List<String> candidates = new ArrayList<>();
        String workspaceNs = "";
        if (StringUtils.hasText(productName)) {
            workspaceNs = productName.trim();
            if (workspaceNs.startsWith("Workspace - ")) {
                workspaceNs = workspaceNs.substring("Workspace - ".length()).trim();
            }
        }
        // 1. Prefer project-scoped product first (e.g. "ws-seang-da9e24-wedding-project" for Monolith)
        //    so a Monolith project does not inherit another project's workspace-level findings.
        if (StringUtils.hasText(fallbackProjectName)) {
            String proj = fallbackProjectName.trim();
            if (StringUtils.hasText(workspaceNs) && !proj.equalsIgnoreCase(workspaceNs)) {
                candidates.add(workspaceNs + "-" + proj);
            }
            candidates.add(proj);
        }
        // 2. Fallback to workspace-scoped product (e.g. "Workspace - ws-seang-da9e24" for Microservices)
        if (StringUtils.hasText(productName)) {
            candidates.add(productName.trim());
            if (!productName.startsWith("Workspace - ")) {
                candidates.add("Workspace - " + productName.trim());
            }
        }
        if (StringUtils.hasText(fallbackProjectName)) {
            candidates.add("Workspace - " + fallbackProjectName.trim());
        }

        for (String candidate : candidates) {
            List<Map<String, Object>> exact = fetchAllPaginated("/api/v2/products/", Map.of("name_exact", candidate), 5);
            if (!exact.isEmpty()) {
                log.info("Resolved Security Report product exact match: '{}'", exact.get(0).get("name"));
                return Optional.of(exact.get(0));
            }
        }

        // Fallback 1: match workspace product by 6-char tenant shortId suffix (e.g. ws-*-da9e24)
        String shortIdSuffix = extractWorkspaceShortIdSuffix(productName);
        if (StringUtils.hasText(shortIdSuffix)) {
            List<Map<String, Object>> suffixMatches = fetchAllPaginated("/api/v2/products/", Map.of("name", shortIdSuffix), 20);
            for (Map<String, Object> m : suffixMatches) {
                String name = asString(m.get("name")).toLowerCase(Locale.ROOT);
                if (name.contains("ws-") && name.endsWith("-" + shortIdSuffix)) {
                    log.info("Resolved Security Report workspace product by tenant suffix '{}': '{}'", shortIdSuffix, m.get("name"));
                    return Optional.of(m);
                }
            }
        }

        // Fallback 2: substring search scoped to workspace/project token
        for (String candidate : candidates) {
            if (candidate.length() < 4) continue;
            List<Map<String, Object>> matches = fetchAllPaginated("/api/v2/products/", Map.of("name", candidate), 10);
            for (Map<String, Object> m : matches) {
                String name = asString(m.get("name"));
                if (name.equalsIgnoreCase(candidate) || name.toLowerCase(Locale.ROOT).contains(candidate.toLowerCase(Locale.ROOT))) {
                    log.info("Resolved Security Report product substring match: '{}'", name);
                    return Optional.of(m);
                }
            }
        }
        log.warn("No Security Report product matched for productName='{}', fallback='{}'", productName, fallbackProjectName);
        return Optional.empty();
    }

    private String extractWorkspaceShortIdSuffix(String raw) {
        if (!StringUtils.hasText(raw)) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        int idx = lower.lastIndexOf('-');
        if (idx < 0 || idx + 1 >= lower.length()) return "";
        String tail = lower.substring(idx + 1);
        if (tail.length() == 6 && tail.matches("[0-9a-f]{6}")) {
            return tail;
        }
        return "";
    }

    private Map<String, Object> fetchAndVerifyFindingOwnership(long authorizedProductId, long findingId) {
        Map<String, Object> finding = getJson("/api/v2/findings/" + findingId + "/");
        long testId = toLong(finding.get("test"));
        if (testId <= 0) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Finding is not associated with an authorized workspace.");
        }
        Map<String, Object> test = getJson("/api/v2/tests/" + testId + "/");
        long engagementId = toLong(test.get("engagement"));
        Map<String, Object> engagement = getJson("/api/v2/engagements/" + engagementId + "/");
        long findingProductId = toLong(engagement.get("product"));
        if (findingProductId != authorizedProductId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Finding does not belong to this workspace.");
        }
        return finding;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Normalization & White-Labeling helpers
    // ─────────────────────────────────────────────────────────────────────────

    private Map<String, Object> normalizeFindingSummary(Map<String, Object> f, Map<Long, String> engagementServiceMap) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", toLong(f.get("id")));
        item.put("title", whiteLabel(asString(f.get("title"))));
        item.put("severity", normalizeSeverity(asString(f.get("severity"))));
        item.put("status", resolveFindingStatus(f));
        item.put("cve", extractCve(f));
        item.put("cwe", f.get("cwe"));
        item.put("cvssv3Score", f.get("cvssv3_score"));
        item.put("componentName", asString(f.get("component_name")));
        item.put("componentVersion", asString(f.get("component_version")));
        item.put("fixVersion", extractFixVersion(f));
        item.put("filePath", asString(f.get("file_path")));
        item.put("serviceName", resolveServiceNameForFinding(f, engagementServiceMap));
        item.put("date", asString(f.get("date")));
        item.put("slaExpirationDate", asString(f.get("sla_expiration_date")));
        item.put("slaDaysRemaining", computeSlaDaysRemaining(f));
        item.put("slaBreached", isSlaBreached(f));
        item.put("active", toBool(f.get("active")));
        item.put("verified", toBool(f.get("verified")));
        item.put("mitigated", toBool(f.get("is_mitigated")));
        item.put("falsePositive", toBool(f.get("false_p")));
        item.put("riskAccepted", toBool(f.get("risk_accepted")));
        return item;
    }

    private List<Map<String, Object>> normalizeNotes(Object notesObj) {
        List<Map<String, Object>> notes = new ArrayList<>();
        if (notesObj instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> n = new LinkedHashMap<>();
                    n.put("id", toLong(m.get("id")));
                    n.put("entry", whiteLabel(String.valueOf(m.get("entry") == null ? "" : m.get("entry"))));
                    n.put("date", String.valueOf(m.get("date") == null ? "" : m.get("date")));
                    Object author = m.get("author");
                    String authorName = "Security Reviewer";
                    if (author instanceof Map<?, ?> am && am.get("username") != null) {
                        authorName = String.valueOf(am.get("username"));
                    }
                    n.put("author", authorName);
                    notes.add(n);
                }
            }
        }
        return notes;
    }

    private Map<Long, String> buildEngagementServiceMap(List<Map<String, Object>> engagements) {
        Map<Long, String> map = new HashMap<>();
        for (Map<String, Object> e : engagements) {
            long id = toLong(e.get("id"));
            String name = asString(e.get("name"));
            map.put(id, extractServiceFromEngagementName(name));
        }
        return map;
    }

    private Map<Long, String> buildTestVersionMap(List<Map<String, Object>> tests, List<Map<String, Object>> engagements) {
        Map<Long, Map<String, Object>> engById = new HashMap<>();
        for (Map<String, Object> e : engagements) {
            engById.put(toLong(e.get("id")), e);
        }
        // Sort newest tests first so LinkedHashMap iteration preserves newest versions first
        List<Map<String, Object>> sortedTests = new ArrayList<>(tests);
        sortedTests.sort((a, b) -> Long.compare(toLong(b.get("id")), toLong(a.get("id"))));

        Map<Long, String> map = new LinkedHashMap<>();
        for (Map<String, Object> t : sortedTests) {
            long testId = toLong(t.get("id"));
            Map<String, Object> eng = engById.get(toLong(t.get("engagement")));
            String label = resolveTestVersionLabel(t, eng);
            if (StringUtils.hasText(label)) {
                map.put(testId, label);
            }
        }
        return map;
    }

    private String resolveTestVersionLabel(Map<String, Object> test, Map<String, Object> eng) {
        String ver = asString(test.get("version"));
        if (!StringUtils.hasText(ver) && eng != null) {
            ver = asString(eng.get("version"));
        }
        if (StringUtils.hasText(ver)) {
            return ver.trim();
        }
        String buildId = asString(test.get("build_id"));
        if (!StringUtils.hasText(buildId) && eng != null) {
            buildId = asString(eng.get("build_id"));
        }
        if (StringUtils.hasText(buildId)) {
            String cleaned = buildId.trim();
            return cleaned.startsWith("#") || cleaned.toLowerCase(Locale.ROOT).startsWith("build")
                    ? cleaned
                    : "Build #" + cleaned;
        }
        if (eng != null) {
            String engName = asString(eng.get("name")).trim();
            if (engName.matches("^Jenkins-(\\d+)-.*")) {
                return "Build #" + engName.replaceFirst("^Jenkins-(\\d+)-.*", "$1");
            }
        }
        String branch = asString(test.get("branch_tag"));
        if (!StringUtils.hasText(branch) && eng != null) {
            branch = asString(eng.get("branch_tag"));
        }
        if (StringUtils.hasText(branch)) {
            return branch.trim();
        }
        String date = asString(test.get("target_start"));
        if (date.length() >= 10) {
            return "Scan " + date.substring(0, 10);
        }
        return "Latest";
    }

    private String resolveServiceNameForFinding(Map<String, Object> f, Map<Long, String> engagementServiceMap) {
        Object related = f.get("related_fields");
        if (related instanceof Map<?, ?> rel) {
            Object testObj = rel.get("test");
            if (testObj instanceof Map<?, ?> t) {
                Object engObj = t.get("engagement");
                if (engObj instanceof Map<?, ?> e && e.get("name") != null) {
                    return extractServiceFromEngagementName(String.valueOf(e.get("name")));
                }
            }
        }
        String filePath = asString(f.get("file_path"));
        if (filePath.contains("/")) {
            String first = filePath.split("/")[0];
            if (first.endsWith("-service")) {
                return first;
            }
        }
        if (!engagementServiceMap.isEmpty()) {
            return engagementServiceMap.values().iterator().next();
        }
        return "workspace";
    }

    private String extractServiceFromEngagementName(String name) {
        if (!StringUtils.hasText(name)) return "workspace";
        String cleaned = name.trim();
        // Legacy pattern: Jenkins-<buildNumber>-<serviceName>
        if (cleaned.matches("^Jenkins-\\d+-.+")) {
            return cleaned.replaceFirst("^Jenkins-\\d+-", "");
        }
        return cleaned;
    }

    private String extractServiceFromTitle(String title) {
        if (!StringUtils.hasText(title)) return "workspace";
        String[] parts = title.split(" - ");
        if (parts.length >= 2) {
            return parts[1].trim();
        }
        return whiteLabel(title);
    }

    private String extractCve(Map<String, Object> f) {
        String cve = asString(f.get("cve")).trim();
        if (StringUtils.hasText(cve)) return cve;
        Object vulnIds = f.get("vulnerability_ids");
        if (vulnIds instanceof List<?> list && !list.isEmpty()) {
            Object first = list.get(0);
            if (first instanceof Map<?, ?> m && m.get("vulnerability_id") != null) {
                return String.valueOf(m.get("vulnerability_id"));
            }
        }
        return "";
    }

    private String extractFixVersion(Map<String, Object> f) {
        String fix = asString(f.get("fix_available")).trim();
        String mitigation = asString(f.get("mitigation"));
        if (StringUtils.hasText(mitigation)) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?i)(?:fixed\\s+version|upgrade\\s+to|update\\s+to|fix\\s+version)[:\\s]+([A-Za-z0-9._~+-]+)")
                    .matcher(mitigation);
            if (m.find()) {
                return m.group(1);
            }
        }
        return "true".equalsIgnoreCase(fix) ? "Available" : "";
    }

    private boolean hasFixAvailable(Map<String, Object> f) {
        return StringUtils.hasText(extractFixVersion(f)) || toBool(f.get("fix_available"));
    }

    private Integer computeSlaDaysRemaining(Map<String, Object> f) {
        LocalDate exp = parseLocalDate(asString(f.get("sla_expiration_date")));
        if (exp == null) return null;
        return (int) java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(ZoneOffset.UTC), exp);
    }

    private boolean isSlaBreached(Map<String, Object> f) {
        Integer days = computeSlaDaysRemaining(f);
        return days != null && days < 0 && toBool(f.get("active"));
    }

    private String resolveFindingStatus(Map<String, Object> f) {
        if (toBool(f.get("risk_accepted"))) return "RISK_ACCEPTED";
        if (toBool(f.get("false_p"))) return "FALSE_POSITIVE";
        if (toBool(f.get("is_mitigated"))) return "MITIGATED";
        if (toBool(f.get("verified")) && toBool(f.get("active"))) return "VERIFIED";
        return toBool(f.get("active")) ? "ACTIVE" : "MITIGATED";
    }

    private String computeGrade(int critical, int high, int medium, int low) {
        if (critical >= 3) return "F";
        if (critical >= 1) return "D";
        if (high >= 5) return "D";
        if (high >= 1) return "C";
        if (medium >= 5 || low >= 15) return "B";
        return "A";
    }

    private String normalizeSeverity(String raw) {
        if (!StringUtils.hasText(raw)) return "Info";
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "critical" -> "Critical";
            case "high" -> "High";
            case "medium" -> "Medium";
            case "low" -> "Low";
            default -> "Info";
        };
    }

    private int severityRank(String severity) {
        return switch (severity) {
            case "Critical" -> 5;
            case "High" -> 4;
            case "Medium" -> 3;
            case "Low" -> 2;
            default -> 1;
        };
    }

    private String whiteLabel(String text) {
        if (text == null) return "";
        return text
                .replaceAll("(?i)DefectDojo", "Security Engine")
                .replaceAll("(?i)Trivy Scan", "Container Security Scan")
                .replaceAll("(?i)Trivy", "Security Scanner");
    }

    // ─────────────────────────────────────────────────────────────────────────
    // HTTP helpers
    // ─────────────────────────────────────────────────────────────────────────

    private List<Map<String, Object>> fetchAllPaginated(String path, Map<String, String> queryParams, int limit) {
        boolean isFindings = "/api/v2/findings/".equals(path);
        int pageSize = isFindings ? 100 : limit;
        int maxPages = isFindings ? 20 : (limit >= 100 ? 10 : 1);

        Map<String, String> effectiveParams = new TreeMap<>(queryParams);
        if (isFindings && !effectiveParams.containsKey("duplicate")) {
            effectiveParams.put("duplicate", "false");
        }

        UriComponentsBuilder baseUri = UriComponentsBuilder.fromPath(path)
                .queryParam("limit", pageSize);
        effectiveParams.forEach(baseUri::queryParam);
        String cacheKey = baseUri.build().toUriString();

        long now = System.currentTimeMillis();
        CachedList cached = paginatedCache.get(cacheKey);
        if (cached != null && now < cached.expiresAtMs()) {
            return cached.items();
        }

        // Single-flight per URI: prevents concurrent UI requests from saturating upstream workers
        Object lock = inFlightLocks.computeIfAbsent(cacheKey, k -> new Object());
        synchronized (lock) {
            long recheckNow = System.currentTimeMillis();
            CachedList recheck = paginatedCache.get(cacheKey);
            if (recheck != null && recheckNow < recheck.expiresAtMs()) {
                return recheck.items();
            }

            List<Map<String, Object>> all = new ArrayList<>();
            int offset = 0;
            for (int page = 0; page < maxPages; page++) {
                UriComponentsBuilder pageUri = UriComponentsBuilder.fromPath(path)
                        .queryParam("limit", pageSize);
                if (offset > 0) {
                    pageUri.queryParam("offset", offset);
                }
                effectiveParams.forEach(pageUri::queryParam);

                Map<String, Object> response = getJson(pageUri.build().toUriString());
                Object results = response.get("results");
                int batchCount = 0;
                if (results instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> m) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> cast = (Map<String, Object>) m;
                            all.add(cast);
                            batchCount++;
                        }
                    }
                }

                Object next = response.get("next");
                boolean hasNext = next != null && !String.valueOf(next).isBlank() && !"null".equalsIgnoreCase(String.valueOf(next));
                if (!hasNext || batchCount < pageSize) {
                    break;
                }
                offset += pageSize;
            }

            List<Map<String, Object>> out = List.copyOf(all);
            paginatedCache.put(cacheKey, new CachedList(out, System.currentTimeMillis() + CACHE_TTL_MS));
            return out;
        }
    }

    private Map<String, Object> getJson(String uri) {
        try {
            Map<String, Object> body = restClient.get()
                    .uri(uri)
                    .retrieve()
                    .body(MAP_TYPE);
            return body == null ? Map.of() : body;
        } catch (HttpStatusCodeException ex) {
            log.warn("Security Engine GET {} failed with HTTP {}: {}", uri, ex.getStatusCode().value(), ex.getResponseBodyAsString());
            throw new ResponseStatusException(
                    ex.getStatusCode().value() == 404 ? HttpStatus.NOT_FOUND : HttpStatus.BAD_GATEWAY,
                    "Security Engine returned HTTP " + ex.getStatusCode().value() + "."
            );
        } catch (ResourceAccessException ex) {
            log.warn("Security Engine GET {} unreachable/timed out: {}", uri, ex.getMessage());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Security Engine is temporarily unreachable or timed out. Please retry in a moment."
            );
        } catch (RestClientException ex) {
            log.warn("Security Engine GET {} failed to parse response: {}", uri, ex.getMessage());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Security Engine returned an invalid response. Please retry in a moment."
            );
        }
    }

    private void patchJson(String uri, Object payload) {
        try {
            restClient.patch()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .toBodilessEntity();
            paginatedCache.clear();
        } catch (HttpStatusCodeException ex) {
            log.warn("Security Engine PATCH {} failed with HTTP {}: {}", uri, ex.getStatusCode().value(), ex.getResponseBodyAsString());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Security Engine rejected update (HTTP " + ex.getStatusCode().value() + ")."
            );
        }
    }

    private void postJson(String uri, Object payload) {
        try {
            restClient.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .toBodilessEntity();
            paginatedCache.clear();
        } catch (HttpStatusCodeException ex) {
            log.warn("Security Engine POST {} failed with HTTP {}: {}", uri, ex.getStatusCode().value(), ex.getResponseBodyAsString());
            throw new ResponseStatusException(
                    HttpStatus.BAD_GATEWAY,
                    "Security Engine rejected request (HTTP " + ex.getStatusCode().value() + ")."
            );
        }
    }

    private Map<String, Object> unconfiguredPayload(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", false);
        m.put("hasData", false);
        m.put("message", message);
        return m;
    }

    private Map<String, Object> emptyOverviewPayload(String productName, String fallbackProjectName) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", true);
        m.put("hasData", false);
        m.put("productName", StringUtils.hasText(productName) ? productName : fallbackProjectName);
        m.put("grade", "A");
        m.put("activeEngagements", 0);
        Map<String, Object> emptySummary = new LinkedHashMap<>();
        emptySummary.put("critical", 0);
        emptySummary.put("high", 0);
        emptySummary.put("medium", 0);
        emptySummary.put("low", 0);
        emptySummary.put("info", 0);
        emptySummary.put("active", 0);
        emptySummary.put("mitigated", 0);
        emptySummary.put("riskAccepted", 0);
        emptySummary.put("falsePositive", 0);
        emptySummary.put("slaBreached", 0);
        emptySummary.put("fixAvailable", 0);
        m.put("summary", emptySummary);
        m.put("last7Days", Map.of("opened", 0, "closed", 0, "riskAccepted", 0));
        m.put("monthlyTrend", List.of());
        m.put("services", List.of());
        m.put("lastUpdatedAt", Instant.now().toString());
        return m;
    }

    private Map<String, Object> emptyFacets() {
        return Map.of(
                "severities", Map.of("Critical", 0, "High", 0, "Medium", 0, "Low", 0, "Info", 0),
                "statuses", Map.of("ACTIVE", 0, "VERIFIED", 0, "MITIGATED", 0, "FALSE_POSITIVE", 0, "RISK_ACCEPTED", 0),
                "services", Map.of(),
                "versions", Map.of()
        );
    }

    private LocalDate parseLocalDate(String value) {
        if (!StringUtils.hasText(value) || value.length() < 10) return null;
        try {
            return LocalDate.parse(value.substring(0, 10));
        } catch (Exception ignored) {
            return null;
        }
    }

    private String asString(Object obj) {
        return obj == null ? "" : String.valueOf(obj);
    }

    private long toLong(Object obj) {
        if (obj instanceof Number n) return n.longValue();
        if (obj instanceof String s && StringUtils.hasText(s)) {
            try { return Long.parseLong(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return 0L;
    }

    private int toInt(Object obj) {
        if (obj instanceof Number n) return n.intValue();
        return 0;
    }

    private boolean toBool(Object obj) {
        if (obj instanceof Boolean b) return b;
        return "true".equalsIgnoreCase(asString(obj));
    }

    private String trimTrailingSlash(String url) {
        if (url == null) return "";
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}

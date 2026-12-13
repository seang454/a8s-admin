package co.istad.security.infrastructure.scanners.adapter;

import co.istad.security.service.port.output.CodeQualityEnginePort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

@Slf4j
@Component
public class SonarQubeCodeQualityAdapter implements CodeQualityEnginePort {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() {};

    private static final Pattern VENDOR_NAME_PATTERN = Pattern.compile(
            "(?i)\\b(sonarqube|sonarsource|sonarcloud|sonarlint)\\b"
    );

    private static final String PORTFOLIO_METRICS = String.join(",",
            "alert_status",
            "ncloc",
            "ncloc_language_distribution",
            "security_rating",
            "reliability_rating",
            "sqale_rating",
            "security_review_rating",
            "software_quality_security_rating",
            "software_quality_reliability_rating",
            "software_quality_maintainability_rating",
            "vulnerabilities",
            "bugs",
            "code_smells",
            "software_quality_security_issues",
            "software_quality_reliability_issues",
            "software_quality_maintainability_issues",
            "security_hotspots",
            "security_hotspots_reviewed",
            "coverage",
            "duplicated_lines_density",
            "new_violations",
            "new_coverage",
            "new_duplicated_lines_density",
            "new_security_hotspots",
            "new_security_hotspots_reviewed",
            "new_security_rating",
            "new_reliability_rating",
            "new_maintainability_rating"
    );

    private static final String FULL_MEASURES_METRICS = String.join(",",
            "alert_status",
            "ncloc",
            "lines",
            "statements",
            "functions",
            "classes",
            "files",
            "comment_lines",
            "comment_lines_density",
            "ncloc_language_distribution",
            "complexity",
            "cognitive_complexity",
            // Security
            "vulnerabilities",
            "security_rating",
            "security_remediation_effort",
            "software_quality_security_issues",
            "software_quality_security_rating",
            "software_quality_security_remediation_effort",
            "new_vulnerabilities",
            "new_security_rating",
            "new_security_remediation_effort",
            "new_software_quality_security_issues",
            "new_software_quality_security_rating",
            "new_software_quality_security_remediation_effort",
            // Reliability
            "bugs",
            "reliability_rating",
            "reliability_remediation_effort",
            "software_quality_reliability_issues",
            "software_quality_reliability_rating",
            "software_quality_reliability_remediation_effort",
            "new_bugs",
            "new_reliability_rating",
            "new_reliability_remediation_effort",
            "new_software_quality_reliability_issues",
            "new_software_quality_reliability_rating",
            "new_software_quality_reliability_remediation_effort",
            // Maintainability
            "code_smells",
            "sqale_rating",
            "sqale_index",
            "sqale_debt_ratio",
            "software_quality_maintainability_issues",
            "software_quality_maintainability_rating",
            "software_quality_maintainability_remediation_effort",
            "software_quality_maintainability_debt_ratio",
            "new_code_smells",
            "new_maintainability_rating",
            "new_technical_debt",
            "new_sqale_debt_ratio",
            "new_software_quality_maintainability_issues",
            "new_software_quality_maintainability_rating",
            "new_software_quality_maintainability_remediation_effort",
            "new_software_quality_maintainability_debt_ratio",
            // Security Review
            "security_hotspots",
            "security_hotspots_reviewed",
            "security_review_rating",
            "new_security_hotspots",
            "new_security_hotspots_reviewed",
            "new_security_review_rating",
            // Coverage
            "coverage",
            "line_coverage",
            "branch_coverage",
            "lines_to_cover",
            "uncovered_lines",
            "conditions_to_cover",
            "uncovered_conditions",
            "tests",
            "test_errors",
            "test_failures",
            "new_coverage",
            "new_line_coverage",
            "new_branch_coverage",
            "new_lines_to_cover",
            "new_uncovered_lines",
            // Duplications
            "duplicated_lines_density",
            "duplicated_lines",
            "duplicated_blocks",
            "duplicated_files",
            "new_duplicated_lines_density",
            "new_duplicated_lines",
            "new_duplicated_blocks",
            // Issues & Size
            "violations",
            "open_issues",
            "confirmed_issues",
            "accepted_issues",
            "false_positive_issues",
            "blocker_violations",
            "critical_violations",
            "major_violations",
            "minor_violations",
            "info_violations",
            "new_violations",
            "new_accepted_issues",
            "new_lines"
    );

    private static final String DEFAULT_TREE_METRICS = String.join(",",
            "ncloc",
            "software_quality_security_issues",
            "software_quality_reliability_issues",
            "software_quality_maintainability_issues",
            "vulnerabilities",
            "bugs",
            "code_smells",
            "security_hotspots",
            "coverage",
            "duplicated_lines_density",
            "sqale_index",
            "reliability_rating",
            "security_rating",
            "sqale_rating",
            "complexity"
    );

    private static final String ISSUE_FACETS = String.join(",",
            "cleanCodeAttributeCategories",
            "impactSoftwareQualities",
            "impactSeverities",
            "issueStatuses",
            "scopes",
            "languages",
            "rules",
            "tags",
            "directories",
            "files",
            "assignees",
            "author",
            "sonarsourceSecurity",
            "owaspTop10",
            "owaspTop10-2021",
            "cwe"
    );

    private final WebClient webClient;
    private final String baseUrl;
    private final String token;
    private final Duration timeout;

    public SonarQubeCodeQualityAdapter(
            @Value("${a8s.code-quality.base-url:https://sonarqube-production.seang.shop}") String baseUrl,
            @Value("${a8s.code-quality.token:}") String token,
            @Value("${a8s.code-quality.timeout-seconds:15}") long timeoutSeconds
    ) {
        this.baseUrl = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        this.token = token == null ? "" : token.trim();
        this.timeout = Duration.ofSeconds(Math.max(3, timeoutSeconds));
        WebClient.Builder builder = WebClient.builder()
                .baseUrl(this.baseUrl)
                .codecs(cfg -> cfg.defaultCodecs().maxInMemorySize(8 * 1024 * 1024));
        if (!this.token.isBlank()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + this.token);
        }
        this.webClient = builder.build();
    }

    @Override
    public Map<String, Object> listComponents(String prefix, String fallbackName) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("configured", !baseUrl.isBlank());

        try {
            List<Map<String, Object>> components = searchProjectsByQuery(prefix);
            if (components.isEmpty() && fallbackName != null && !fallbackName.isBlank()
                    && !fallbackName.equalsIgnoreCase(prefix)) {
                components = searchProjectsByQuery(fallbackName);
            }

            List<String> keys = new ArrayList<>();
            for (Map<String, Object> comp : components) {
                Object key = comp.get("key");
                if (key instanceof String k && !k.isBlank()) {
                    keys.add(k);
                }
            }

            Map<String, Map<String, String>> measuresByKey = fetchMeasuresForProjects(keys);

            List<Map<String, Object>> enriched = new ArrayList<>();
            for (Map<String, Object> comp : components) {
                Map<String, Object> item = new LinkedHashMap<>();
                String key = str(comp.get("key"));
                String name = str(comp.get("name"));
                item.put("key", key);
                item.put("name", name);
                item.put("visibility", str(comp.get("visibility")));
                Object analysisDate = comp.get("analysisDate") != null
                        ? comp.get("analysisDate")
                        : comp.get("lastAnalysisDate");
                item.put("lastAnalysisDate", analysisDate);
                item.put("tags", comp.getOrDefault("tags", List.of()));
                item.put("measures", measuresByKey.getOrDefault(key, Map.of()));
                enriched.add(item);
            }

            result.put("available", true);
            result.put("total", enriched.size());
            result.put("components", enriched);
            return result;
        } catch (Exception ex) {
            log.warn("Failed to list code quality components for prefix='{}': {}", prefix, ex.getMessage());
            result.put("available", false);
            result.put("total", 0);
            result.put("components", List.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getProjectInfo(String componentKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> nav = getJson("/api/navigation/component", Map.of("component", componentKey));
            Map<String, Object> qg = safeGetJson("/api/qualitygates/get_by_project", Map.of("project", componentKey));
            Map<String, Object> measures = safeGetJson("/api/measures/component", Map.of(
                    "component", componentKey,
                    "metricKeys", "ncloc,ncloc_language_distribution"
            ));

            result.put("available", true);
            result.put("navigation", sanitizeObject(nav));
            result.put("qualityGate", qg.getOrDefault("qualityGate", Map.of()));
            result.put("measures", extractMeasuresMap(measures));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load project info for {}: {}", componentKey, ex.getMessage());
            result.put("available", false);
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getOverview(String componentKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> qgResp = safeGetJson("/api/qualitygates/project_status", Map.of("projectKey", componentKey));
            Map<String, Object> measureResp = getMeasuresComponentResilient(
                    componentKey, FULL_MEASURES_METRICS, "period"
            );
            Map<String, Object> navResp = safeGetJson("/api/navigation/component", Map.of("component", componentKey));
            Map<String, Object> ceResp = safeGetJson("/api/ce/component", Map.of("component", componentKey));

            result.put("available", true);
            result.put("componentKey", componentKey);
            result.put("qualityGate", qgResp.getOrDefault("projectStatus", Map.of()));
            result.put("measures", extractMeasuresMap(measureResp));
            result.put("period", measureResp.get("period"));
            result.put("periods", measureResp.getOrDefault("periods", List.of()));
            result.put("navigation", sanitizeObject(navResp));

            Object currentTask = ceResp.get("current");
            if (currentTask instanceof Map<?, ?> taskMap) {
                result.put("lastAnalysis", sanitizeObject(taskMap));
            }
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load overview for {}: {}", componentKey, ex.getMessage());
            result.put("available", false);
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> searchIssues(String componentKey, Map<String, String> filters) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("componentKeys", componentKey);
            params.put("facets", ISSUE_FACETS);
            params.put("additionalFields", "_all");
            params.put("ps", filters.getOrDefault("ps", "50"));
            params.put("p", filters.getOrDefault("p", "1"));

            List<String> allowed = List.of(
                    "inNewCodePeriod",
                    "impactSoftwareQualities",
                    "impactSeverities",
                    "cleanCodeAttributeCategories",
                    "scopes",
                    "issueStatuses",
                    "languages",
                    "rules",
                    "tags",
                    "directories",
                    "files",
                    "assignees",
                    "authors",
                    "createdAfter",
                    "createdBefore",
                    "sonarsourceSecurity",
                    "owaspTop10",
                    "owaspTop10-2021",
                    "cwe",
                    "s",
                    "asc"
            );
            for (String key : allowed) {
                String val = filters.get(key);
                if (val != null && !val.isBlank()) {
                    params.put(key, val.trim());
                }
            }

            Map<String, Object> response = getJson("/api/issues/search", params);
            result.put("available", true);
            result.put("total", response.getOrDefault("total", 0));
            result.put("effortTotal", response.getOrDefault("effortTotal", 0));
            result.put("paging", response.getOrDefault("paging", Map.of()));
            result.put("issues", sanitizeObject(response.getOrDefault("issues", List.of())));
            result.put("components", response.getOrDefault("components", List.of()));
            result.put("rules", sanitizeObject(response.getOrDefault("rules", List.of())));
            result.put("facets", sanitizeFacets(response.getOrDefault("facets", List.of())));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to search issues for {}: {}", componentKey, ex.getMessage());
            result.put("available", false);
            result.put("issues", List.of());
            result.put("facets", List.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getSourceLines(String fileKey, Integer from, Integer to) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("key", fileKey);
            if (from != null && from > 0) {
                params.put("from", String.valueOf(from));
            }
            if (to != null && to > 0) {
                params.put("to", String.valueOf(to));
            }
            Map<String, Object> resp = getJson("/api/sources/lines", params);
            result.put("available", true);
            result.put("sources", resp.getOrDefault("sources", List.of()));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load source lines for {}: {}", fileKey, ex.getMessage());
            result.put("available", false);
            result.put("sources", List.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getRuleDetails(String ruleKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> resp = getJson("/api/rules/show", Map.of("key", ruleKey));
            result.put("available", true);
            result.put("rule", sanitizeObject(resp.getOrDefault("rule", Map.of())));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load rule details for {}: {}", ruleKey, ex.getMessage());
            result.put("available", false);
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getIssueChangelog(String issueKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> resp = getJson("/api/issues/changelog", Map.of("issue", issueKey));
            result.put("available", true);
            result.put("changelog", sanitizeObject(resp.getOrDefault("changelog", List.of())));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load changelog for {}: {}", issueKey, ex.getMessage());
            result.put("available", false);
            result.put("changelog", List.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> transitionIssue(String issueKey, String transition) {
        try {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("issue", issueKey);
            form.add("transition", transition);
            Map<String, Object> resp = postForm("/api/issues/do_transition", form);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("issue", sanitizeObject(resp.getOrDefault("issue", Map.of())));
            return out;
        } catch (Exception ex) {
            return Map.of("ok", false, "message", friendlyError(ex));
        }
    }

    @Override
    public Map<String, Object> addIssueComment(String issueKey, String text) {
        try {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("issue", issueKey);
            form.add("text", text);
            Map<String, Object> resp = postForm("/api/issues/add_comment", form);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("issue", sanitizeObject(resp.getOrDefault("issue", Map.of())));
            return out;
        } catch (Exception ex) {
            return Map.of("ok", false, "message", friendlyError(ex));
        }
    }

    @Override
    public Map<String, Object> bulkChangeIssues(List<String> issueKeys, String transition, List<String> addTags) {
        try {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("issues", String.join(",", issueKeys));
            if (transition != null && !transition.isBlank()) {
                form.add("do_transition", transition);
            }
            if (addTags != null && !addTags.isEmpty()) {
                form.add("add_tags", String.join(",", addTags));
            }
            Map<String, Object> resp = postForm("/api/issues/bulk_change", form);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("result", resp);
            return out;
        } catch (Exception ex) {
            return Map.of("ok", false, "message", friendlyError(ex));
        }
    }

    @Override
    public Map<String, Object> searchHotspots(String componentKey, Map<String, String> filters) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("projectKey", componentKey);
            params.put("ps", filters.getOrDefault("ps", "50"));
            params.put("p", filters.getOrDefault("p", "1"));
            if (filters.containsKey("status") && !filters.get("status").isBlank()) {
                params.put("status", filters.get("status"));
            }
            if (filters.containsKey("inNewCodePeriod") && !filters.get("inNewCodePeriod").isBlank()) {
                params.put("inNewCodePeriod", filters.get("inNewCodePeriod"));
            }
            Map<String, Object> resp = getJson("/api/hotspots/search", params);
            result.put("available", true);
            result.put("paging", resp.getOrDefault("paging", Map.of()));
            result.put("hotspots", sanitizeObject(resp.getOrDefault("hotspots", List.of())));
            result.put("components", resp.getOrDefault("components", List.of()));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to search hotspots for {}: {}", componentKey, ex.getMessage());
            result.put("available", false);
            result.put("hotspots", List.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getHotspotDetail(String hotspotKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> resp = getJson("/api/hotspots/show", Map.of("hotspot", hotspotKey));
            result.put("available", true);
            result.put("hotspot", sanitizeObject(resp));
            return result;
        } catch (Exception ex) {
            result.put("available", false);
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> changeHotspotStatus(String hotspotKey, String status, String resolution, String comment) {
        try {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("hotspot", hotspotKey);
            form.add("status", status);
            if (resolution != null && !resolution.isBlank()) {
                form.add("resolution", resolution);
            }
            if (comment != null && !comment.isBlank()) {
                form.add("comment", comment);
            }
            postForm("/api/hotspots/change_status", form);
            return Map.of("ok", true);
        } catch (Exception ex) {
            return Map.of("ok", false, "message", friendlyError(ex));
        }
    }

    @Override
    public Map<String, Object> getCodeTree(
            String componentKey,
            String query,
            String strategy,
            String metricKeys,
            Integer page,
            Integer pageSize
    ) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, String> params = new LinkedHashMap<>();
            params.put("component", componentKey);
            params.put("strategy", (strategy == null || strategy.isBlank()) ? "children" : strategy);
            params.put("metricKeys", (metricKeys == null || metricKeys.isBlank()) ? DEFAULT_TREE_METRICS : metricKeys);
            params.put("ps", String.valueOf(pageSize == null ? 100 : Math.min(pageSize, 500)));
            params.put("p", String.valueOf(page == null ? 1 : Math.max(page, 1)));
            if (query != null && !query.isBlank()) {
                params.put("q", query.trim());
            }
            Map<String, Object> resp = getJson("/api/measures/component_tree", params);
            result.put("available", true);
            result.put("paging", resp.getOrDefault("paging", Map.of()));
            result.put("baseComponent", resp.getOrDefault("baseComponent", Map.of()));
            result.put("components", resp.getOrDefault("components", List.of()));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load code tree for {}: {}", componentKey, ex.getMessage());
            result.put("available", false);
            result.put("components", List.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getMeasuresDetail(String componentKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> resp = getMeasuresComponentResilient(
                    componentKey, FULL_MEASURES_METRICS, "metrics,period"
            );
            result.put("available", true);
            result.put("componentKey", componentKey);
            result.put("measures", extractMeasuresMap(resp));
            result.put("period", resp.get("period"));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load measures detail for {}: {}", componentKey, ex.getMessage());
            result.put("available", false);
            result.put("measures", Map.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @Override
    public Map<String, Object> getActivity(String componentKey, String metrics, String from, String to) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, String> analysisParams = new LinkedHashMap<>();
            analysisParams.put("project", componentKey);
            analysisParams.put("ps", "30");
            if (from != null && !from.isBlank()) analysisParams.put("from", from);
            if (to != null && !to.isBlank()) analysisParams.put("to", to);

            Map<String, Object> analysesResp = safeGetJson("/api/project_analyses/search", analysisParams);

            String historyMetrics = (metrics == null || metrics.isBlank())
                    ? "bugs,vulnerabilities,code_smells,coverage,duplicated_lines_density,ncloc,security_hotspots"
                    : metrics;

            Map<String, String> historyParams = new LinkedHashMap<>();
            historyParams.put("component", componentKey);
            historyParams.put("metrics", historyMetrics);
            historyParams.put("ps", "100");
            if (from != null && !from.isBlank()) historyParams.put("from", from);
            if (to != null && !to.isBlank()) historyParams.put("to", to);

            Map<String, Object> historyResp = safeGetJson("/api/measures/search_history", historyParams);

            result.put("available", true);
            result.put("analyses", sanitizeObject(analysesResp.getOrDefault("analyses", List.of())));
            result.put("measures", historyResp.getOrDefault("measures", List.of()));
            return result;
        } catch (Exception ex) {
            log.warn("Failed to load activity for {}: {}", componentKey, ex.getMessage());
            result.put("available", false);
            result.put("analyses", List.of());
            result.put("measures", List.of());
            result.put("message", friendlyError(ex));
            return result;
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> searchProjectsByQuery(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        Map<String, Object> resp = getJson("/api/components/search_projects", Map.of(
                "filter", "query = \"" + query.replace("\"", "") + "\"",
                "f", "analysisDate",
                "ps", "100"
        ));
        Object raw = resp.get("components");
        if (raw instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
            return out;
        }
        return List.of();
    }

    private Map<String, Map<String, String>> fetchMeasuresForProjects(List<String> projectKeys) {
        if (projectKeys.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<String, String>> byProject = new LinkedHashMap<>();
        try {
            Map<String, Object> resp = getJson("/api/measures/search", Map.of(
                    "projectKeys", String.join(",", projectKeys),
                    "metricKeys", PORTFOLIO_METRICS
            ));
            Object rawMeasures = resp.get("measures");
            if (rawMeasures instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        String component = str(m.get("component"));
                        String metric = str(m.get("metric"));
                        String value = resolveMeasureValue(m);
                        if (!component.isBlank() && !metric.isBlank() && value != null) {
                            byProject.computeIfAbsent(component, k -> new LinkedHashMap<>()).put(metric, value);
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Bulk measures/search failed ({}), falling back to per-component fetch", ex.getMessage());
            for (String key : projectKeys) {
                Map<String, Object> compResp = safeGetJson("/api/measures/component", Map.of(
                        "component", key,
                        "metricKeys", PORTFOLIO_METRICS
                ));
                byProject.put(key, extractMeasuresMap(compResp));
            }
        }
        return byProject;
    }

    private Map<String, String> extractMeasuresMap(Map<String, Object> response) {
        Map<String, String> map = new LinkedHashMap<>();
        Object compObj = response.get("component");
        if (compObj instanceof Map<?, ?> compMap) {
            Object rawMeasures = compMap.get("measures");
            if (rawMeasures instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        String metric = str(m.get("metric"));
                        String value = resolveMeasureValue(m);
                        if (!metric.isBlank() && value != null) {
                            map.put(metric, value);
                        }
                    }
                }
            }
        }
        return map;
    }

    private String resolveMeasureValue(Map<?, ?> m) {
        Object direct = m.get("value");
        if (direct != null && !String.valueOf(direct).isBlank()) {
            return String.valueOf(direct);
        }
        Object period = m.get("period");
        if (period instanceof Map<?, ?> p && p.get("value") != null) {
            return String.valueOf(p.get("value"));
        }
        Object periods = m.get("periods");
        if (periods instanceof List<?> pList && !pList.isEmpty() && pList.get(0) instanceof Map<?, ?> p0 && p0.get("value") != null) {
            return String.valueOf(p0.get("value"));
        }
        return null;
    }

    private Map<String, Object> getJson(String path, Map<String, String> queryParams) {
        Map<String, Object> resp = webClient.get()
                .uri(uriBuilder -> {
                    uriBuilder.path(path);
                    queryParams.forEach(uriBuilder::queryParam);
                    return uriBuilder.build();
                })
                .accept(MediaType.APPLICATION_JSON)
                .retrieve()
                .bodyToMono(MAP_TYPE)
                .timeout(timeout)
                .block();
        return resp != null ? resp : Map.of();
    }

    private Map<String, Object> safeGetJson(String path, Map<String, String> queryParams) {
        try {
            return getJson(path, queryParams);
        } catch (Exception ex) {
            log.debug("Optional code quality call {} failed: {}", path, ex.getMessage());
            return Map.of();
        }
    }

    private Map<String, Object> postForm(String path, MultiValueMap<String, String> formData) {
        Map<String, Object> resp = webClient.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromFormData(formData))
                .retrieve()
                .bodyToMono(MAP_TYPE)
                .timeout(timeout)
                .block();
        return resp != null ? resp : Map.of();
    }

    private Object sanitizeFacets(Object rawFacets) {
        if (!(rawFacets instanceof List<?> list)) {
            return List.of();
        }
        List<Object> out = new ArrayList<>();
        for (Object f : list) {
            if (f instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : m.entrySet()) {
                    String k = String.valueOf(entry.getKey());
                    Object v = entry.getValue();
                    if ("property".equals(k) && "sonarsourceSecurity".equals(String.valueOf(v))) {
                        copy.put(k, "platformSecurity");
                    } else if ("property".equals(k) && "author".equals(String.valueOf(v))) {
                        copy.put(k, "authors");
                    } else {
                        copy.put(k, sanitizeObject(v));
                    }
                }
                out.add(copy);
            }
        }
        return out;
    }

    private Object sanitizeObject(Object value) {
        if (value == null) return null;
        if (value instanceof String s) {
            return sanitizeString(s);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(sanitizeObject(item));
            }
            return out;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), sanitizeObject(entry.getValue()));
            }
            return out;
        }
        return value;
    }

    private String sanitizeString(String text) {
        if (text == null || text.isBlank()) return text;
        return VENDOR_NAME_PATTERN.matcher(text).replaceAll("Code Quality Engine");
    }

    private Map<String, Object> getMeasuresComponentResilient(
            String componentKey,
            String metricKeysCsv,
            String additionalFields
    ) {
        try {
            return getJson("/api/measures/component", Map.of(
                    "component", componentKey,
                    "metricKeys", metricKeysCsv,
                    "additionalFields", additionalFields
            ));
        } catch (WebClientResponseException.BadRequest badRequest) {
            String body = badRequest.getResponseBodyAsString();
            log.warn("measures/component 400 for {}: {}", componentKey, body);
            // Strip any unsupported metric keys reported by SonarQube and retry once
            int idx = body.indexOf("not found:");
            if (idx >= 0) {
                String tail = body.substring(idx + "not found:".length())
                        .replaceAll("[\"{}\\[\\]]", "");
                Set<String> invalid = new HashSet<>();
                for (String token : tail.split("[,\\s]+")) {
                    String t = token.trim();
                    if (!t.isBlank()) invalid.add(t);
                }
                List<String> filtered = Arrays.stream(metricKeysCsv.split(","))
                        .map(String::trim)
                        .filter(k -> !k.isBlank() && !invalid.contains(k))
                        .toList();
                if (!filtered.isEmpty()) {
                    return getJson("/api/measures/component", Map.of(
                            "component", componentKey,
                            "metricKeys", String.join(",", filtered),
                            "additionalFields", additionalFields
                    ));
                }
            }
            // Fallback to core portfolio metrics
            return getJson("/api/measures/component", Map.of(
                    "component", componentKey,
                    "metricKeys", PORTFOLIO_METRICS
            ));
        }
    }

    private String friendlyError(Exception ex) {
        if (ex instanceof WebClientResponseException wcre) {
            int code = wcre.getStatusCode().value();
            log.warn("Code Quality Engine HTTP {} body: {}", code, wcre.getResponseBodyAsString());
            if (code == 401 || code == 403) {
                return "Code Quality Engine authentication failed. Verify the configured analysis token.";
            }
            if (code == 404) {
                return "No code quality analysis found yet for this project.";
            }
            return "Code Quality Engine returned HTTP " + code + ".";
        }
        return "Code Quality Engine is temporarily unreachable. Please retry shortly.";
    }

    private String str(Object obj) {
        return obj == null ? "" : String.valueOf(obj);
    }
}

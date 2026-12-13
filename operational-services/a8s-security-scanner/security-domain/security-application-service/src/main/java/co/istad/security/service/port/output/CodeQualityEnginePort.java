package co.istad.security.service.port.output;

import java.util.List;
import java.util.Map;

public interface CodeQualityEnginePort {

    Map<String, Object> listComponents(String prefix, String fallbackName);

    Map<String, Object> getProjectInfo(String componentKey);

    Map<String, Object> getOverview(String componentKey);

    Map<String, Object> searchIssues(String componentKey, Map<String, String> filters);

    Map<String, Object> getSourceLines(String fileKey, Integer from, Integer to);

    Map<String, Object> getRuleDetails(String ruleKey);

    Map<String, Object> getIssueChangelog(String issueKey);

    Map<String, Object> transitionIssue(String issueKey, String transition);

    Map<String, Object> addIssueComment(String issueKey, String text);

    Map<String, Object> bulkChangeIssues(List<String> issueKeys, String transition, List<String> addTags);

    Map<String, Object> searchHotspots(String componentKey, Map<String, String> filters);

    Map<String, Object> getHotspotDetail(String hotspotKey);

    Map<String, Object> changeHotspotStatus(String hotspotKey, String status, String resolution, String comment);

    Map<String, Object> getCodeTree(
            String componentKey,
            String query,
            String strategy,
            String metricKeys,
            Integer page,
            Integer pageSize
    );

    Map<String, Object> getMeasuresDetail(String componentKey);

    Map<String, Object> getActivity(String componentKey, String metrics, String from, String to);
}

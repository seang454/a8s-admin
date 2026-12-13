package co.istad.security.service;

import co.istad.security.service.port.input.CodeQualityUseCase;
import co.istad.security.service.port.output.CodeQualityEnginePort;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class CodeQualityApplicationServiceImpl implements CodeQualityUseCase {

    private final CodeQualityEnginePort codeQualityEnginePort;

    @Override
    public Map<String, Object> listComponents(String prefix, String fallbackName) {
        return codeQualityEnginePort.listComponents(prefix, fallbackName);
    }

    @Override
    public Map<String, Object> getProjectInfo(String componentKey) {
        return codeQualityEnginePort.getProjectInfo(componentKey);
    }

    @Override
    public Map<String, Object> getOverview(String componentKey) {
        return codeQualityEnginePort.getOverview(componentKey);
    }

    @Override
    public Map<String, Object> searchIssues(String componentKey, Map<String, String> filters) {
        return codeQualityEnginePort.searchIssues(componentKey, filters);
    }

    @Override
    public Map<String, Object> getSourceLines(String fileKey, Integer from, Integer to) {
        return codeQualityEnginePort.getSourceLines(fileKey, from, to);
    }

    @Override
    public Map<String, Object> getRuleDetails(String ruleKey) {
        return codeQualityEnginePort.getRuleDetails(ruleKey);
    }

    @Override
    public Map<String, Object> getIssueChangelog(String issueKey) {
        return codeQualityEnginePort.getIssueChangelog(issueKey);
    }

    @Override
    public Map<String, Object> transitionIssue(String issueKey, String transition) {
        return codeQualityEnginePort.transitionIssue(issueKey, transition);
    }

    @Override
    public Map<String, Object> addIssueComment(String issueKey, String text) {
        return codeQualityEnginePort.addIssueComment(issueKey, text);
    }

    @Override
    public Map<String, Object> bulkChangeIssues(List<String> issueKeys, String transition, List<String> addTags) {
        return codeQualityEnginePort.bulkChangeIssues(issueKeys, transition, addTags);
    }

    @Override
    public Map<String, Object> searchHotspots(String componentKey, Map<String, String> filters) {
        return codeQualityEnginePort.searchHotspots(componentKey, filters);
    }

    @Override
    public Map<String, Object> getHotspotDetail(String hotspotKey) {
        return codeQualityEnginePort.getHotspotDetail(hotspotKey);
    }

    @Override
    public Map<String, Object> changeHotspotStatus(String hotspotKey, String status, String resolution, String comment) {
        return codeQualityEnginePort.changeHotspotStatus(hotspotKey, status, resolution, comment);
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
        return codeQualityEnginePort.getCodeTree(componentKey, query, strategy, metricKeys, page, pageSize);
    }

    @Override
    public Map<String, Object> getMeasuresDetail(String componentKey) {
        return codeQualityEnginePort.getMeasuresDetail(componentKey);
    }

    @Override
    public Map<String, Object> getActivity(String componentKey, String metrics, String from, String to) {
        return codeQualityEnginePort.getActivity(componentKey, metrics, from, to);
    }
}

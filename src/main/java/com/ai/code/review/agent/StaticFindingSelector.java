package com.ai.code.review.agent;

import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.ReviewInput;
import com.ai.code.review.contract.ToolFinding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Selects static-analysis findings that may be injected into an agent prompt.
 *
 * Only findings on files changed in this merge request are eligible; findings on
 * unchanged files stay diagnostics and are never shown to the LLM. The count is
 * bounded by {@code review.agent.max-static-findings}.
 */
@Component
public class StaticFindingSelector {

    public static final int DEFAULT_MAX_FINDINGS = 50;

    private final int maxFindings;

    public StaticFindingSelector(@Value("${review.agent.max-static-findings:50}") int maxFindings) {
        this.maxFindings = maxFindings > 0 ? maxFindings : DEFAULT_MAX_FINDINGS;
    }

    public List<ToolFinding> select(ReviewInput input, String tool) {
        if (input == null || input.staticAnalysis() == null || input.staticAnalysis().findings() == null) {
            return List.of();
        }
        Set<String> changedPaths = changedPaths(input.context() == null ? null : input.context().changedFiles());
        if (changedPaths.isEmpty()) {
            return List.of();
        }

        List<ToolFinding> selected = new ArrayList<>();
        for (ToolFinding finding : input.staticAnalysis().findings()) {
            if (selected.size() >= maxFindings) {
                break;
            }
            if (finding == null || !tool.equalsIgnoreCase(finding.tool())) {
                continue;
            }
            if (matchesChangedFile(finding.filePath(), changedPaths)) {
                selected.add(finding);
            }
        }
        return selected;
    }

    private static Set<String> changedPaths(List<ChangedFile> files) {
        Set<String> paths = new LinkedHashSet<>();
        if (files == null) {
            return paths;
        }
        for (ChangedFile file : files) {
            if (file.newPath() != null && !file.newPath().isBlank()) {
                paths.add(file.newPath());
            }
            if (file.oldPath() != null && !file.oldPath().isBlank()) {
                paths.add(file.oldPath());
            }
        }
        return paths;
    }

    private static boolean matchesChangedFile(String findingPath, Set<String> changedPaths) {
        if (findingPath == null || findingPath.isBlank()) {
            return false;
        }
        String path = findingPath.replace('\\', '/');
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        for (String changedPath : changedPaths) {
            if (changedPath.equals(path) || changedPath.endsWith("/" + path)) {
                return true;
            }
        }
        return false;
    }
}

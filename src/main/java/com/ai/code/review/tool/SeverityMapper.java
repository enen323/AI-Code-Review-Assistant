package com.ai.code.review.tool;

import com.ai.code.review.contract.ReviewSeverity;

/**
 * Fixed mapping from tool-native severities to {@link ReviewSeverity}, so agent
 * input does not depend on SpotBugs/Checkstyle naming.
 */
public final class SeverityMapper {

    public static final String TOOL_SPOTBUGS = "spotbugs";
    public static final String TOOL_CHECKSTYLE = "checkstyle";
    public static final String CATEGORY_SECURITY = "SECURITY";
    public static final String CATEGORY_STYLE = "STYLE";

    private SeverityMapper() {
    }

    /** SpotBugs priority 1/2/3 maps to Critical/Major/Minor, anything else to Info. */
    public static ReviewSeverity forSpotBugsPriority(String priority) {
        if (priority == null) {
            return ReviewSeverity.INFO;
        }
        return switch (priority.trim()) {
            case "1" -> ReviewSeverity.CRITICAL;
            case "2" -> ReviewSeverity.MAJOR;
            case "3" -> ReviewSeverity.MINOR;
            default -> ReviewSeverity.INFO;
        };
    }

    /** Checkstyle error/warning/info maps to Major/Minor/Info, anything else to Info. */
    public static ReviewSeverity forCheckstyleSeverity(String severity) {
        if (severity == null) {
            return ReviewSeverity.INFO;
        }
        return switch (severity.trim().toLowerCase()) {
            case "error" -> ReviewSeverity.MAJOR;
            case "warning" -> ReviewSeverity.MINOR;
            default -> ReviewSeverity.INFO;
        };
    }
}

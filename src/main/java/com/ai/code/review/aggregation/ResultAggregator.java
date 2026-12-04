package com.ai.code.review.aggregation;

import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Aggregates, deduplicates, and sorts review results from multiple agents.
 *
 * Produces an AggregatedReport with severity counts, summary text,
 * and results sorted by severity, file, and line number.
 */
@Component
public class ResultAggregator {

    private static final Logger log = LoggerFactory.getLogger(ResultAggregator.class);

    /**
     * Aggregates raw review results into a structured report.
     *
     * @param rawResults the list of raw results from all agents
     * @param prId       the pull request identifier
     * @return aggregated report with deduplicated, sorted results
     */
    public AggregatedReport aggregate(List<ReviewResult> rawResults, String prId) {
        if (rawResults == null || rawResults.isEmpty()) {
            log.info("No results to aggregate for PR {}", prId);
            return new AggregatedReport(prId, "No issues found.", 0, 0, 0, List.of());
        }

        // Step 1: Deduplicate using filePath + positionType + effective line range + category.
        // The higher severity wins; distinct suggestions are merged.
        Map<String, ReviewResult> deduped = new LinkedHashMap<>();
        for (ReviewResult result : rawResults) {
            String key = compositeKey(result);
            ReviewResult existing = deduped.get(key);
            deduped.put(key, existing == null ? result : merge(existing, result));
        }

        List<ReviewResult> uniqueResults = new ArrayList<>(deduped.values());

        // Step 2: Sort — CRITICAL > MAJOR > MINOR > INFO, then by filePath, then by lineStart
        uniqueResults.sort(Comparator
                .comparingInt((ReviewResult r) -> r.severity().ordinal())
                .thenComparing(ReviewResult::filePath, Comparator.nullsLast(String::compareTo))
                .thenComparingInt(ReviewResult::lineStart)
        );

        // Step 3: Count severities
        long criticalCount = countBySeverity(uniqueResults, ReviewSeverity.CRITICAL);
        long majorCount = countBySeverity(uniqueResults, ReviewSeverity.MAJOR);
        long minorCount = countBySeverity(uniqueResults, ReviewSeverity.MINOR);

        // Step 4: Count distinct files
        long fileCount = uniqueResults.stream()
                .map(ReviewResult::filePath)
                .filter(Objects::nonNull)
                .distinct()
                .count();

        // Step 5: Generate summary
        String summary = generateSummary(uniqueResults.size(), criticalCount, majorCount, minorCount, fileCount);

        return new AggregatedReport(
                prId,
                summary,
                (int) criticalCount,
                (int) majorCount,
                (int) minorCount,
                List.copyOf(uniqueResults)
        );
    }

    /**
     * Builds a composite deduplication key. The effective line range is the new
     * range when present, otherwise the old range, otherwise 0-0 for file-level
     * results; {@code positionType} keeps identical old/new numbers distinct.
     */
    private String compositeKey(ReviewResult result) {
        int start;
        int end;
        if (result.newLineStart() > 0) {
            start = result.newLineStart();
            end = result.newLineEnd();
        } else if (result.oldLineStart() > 0) {
            start = result.oldLineStart();
            end = result.oldLineEnd();
        } else {
            start = 0;
            end = 0;
        }
        return (result.filePath() != null ? result.filePath() : "") + "|"
                + result.positionType() + "|"
                + start + "|"
                + end + "|"
                + (result.category() != null ? result.category() : "");
    }

    /**
     * Merges two same-key results: the higher severity supplies the finding
     * (title and description included), while distinct suggestions are appended.
     */
    private ReviewResult merge(ReviewResult current, ReviewResult incoming) {
        ReviewResult winner = incoming.severity().ordinal() < current.severity().ordinal()
                ? incoming : current;
        ReviewResult other = winner == incoming ? current : incoming;
        return new ReviewResult(
                winner.agentId(),
                winner.severity(),
                winner.category(),
                winner.filePath(),
                winner.positionType(),
                winner.oldLineStart(),
                winner.oldLineEnd(),
                winner.newLineStart(),
                winner.newLineEnd(),
                winner.title(),
                winner.description(),
                mergeSuggestions(winner.suggestion(), other.suggestion()));
    }

    private static String mergeSuggestions(String preferred, String other) {
        String first = normalized(preferred);
        String second = normalized(other);
        if (first == null) {
            return second == null ? preferred : second;
        }
        if (second == null || second.equals(first)) {
            return preferred;
        }
        return first + " " + second;
    }

    private static String normalized(String text) {
        return text == null || text.isBlank() ? null : text.trim();
    }

    /**
     * Counts results with the given severity.
     */
    private long countBySeverity(List<ReviewResult> results, ReviewSeverity severity) {
        return results.stream()
                .filter(r -> r.severity() == severity)
                .count();
    }

    /**
     * Generates a human-readable summary string.
     */
    private String generateSummary(int total, long critical, long major, long minor, long files) {
        StringBuilder sb = new StringBuilder("Found ");
        sb.append(critical).append(" critical, ");
        sb.append(major).append(" major, ");
        sb.append(minor).append(" minor issues");
        if (total > 0) {
            sb.append(" across ").append(files).append(" file").append(files != 1 ? "s" : "");
        }
        sb.append(".");
        return sb.toString();
    }
}

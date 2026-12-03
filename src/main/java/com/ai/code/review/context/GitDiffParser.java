package com.ai.code.review.context;

import com.ai.code.review.contract.DiffBlock;
import com.ai.code.review.contract.DiffLine;
import com.ai.code.review.contract.LineType;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * Parses unified diff text into structured {@link DiffBlock} objects carrying
 * {@link DiffLine} entries with old/new line numbers and change type.
 *
 * Context lines carry both old and new line numbers; added lines carry only the
 * new line number; deleted lines carry only the old line number (the absent side
 * is {@code 0}). {@code \ No newline at end of file} markers are not real text
 * and are skipped.
 */
@Component
public class GitDiffParser {

    // Pattern for hunk headers: @@ -oldStart,oldLines +newStart,newLines @@
    private static final Pattern HUNK_HEADER_PATTERN =
            Pattern.compile("^@@\\s+-?(\\d+)(?:,(\\d+))?\\s+\\+?(\\d+)(?:,(\\d+))?\\s+@@.*$");

    /**
     * Parses a unified diff string for a single file into a list of DiffBlocks.
     *
     * @param fileName    the name of the file being diffed
     * @param unifiedDiff the unified diff text for the file
     * @return list of parsed DiffBlock objects
     */
    public List<DiffBlock> parseDiff(String fileName, String unifiedDiff) {
        List<DiffBlock> blocks = new ArrayList<>();

        if (unifiedDiff == null || unifiedDiff.isBlank()) {
            return blocks;
        }

        String[] lines = unifiedDiff.split("\n", -1);
        List<DiffLine> currentLines = new ArrayList<>();
        int oldStart = 0;
        int newStart = 0;
        int oldLines = 0;
        int newLines = 0;
        int oldLine = 0;
        int newLine = 0;
        boolean inHunk = false;

        for (String line : lines) {
            Matcher matcher = HUNK_HEADER_PATTERN.matcher(line);
            if (matcher.matches()) {
                if (inHunk && !currentLines.isEmpty()) {
                    blocks.add(new DiffBlock(
                            fileName, oldStart, newStart,
                            oldLines, newLines,
                            buildHeader(oldStart, oldLines, newStart, newLines),
                            new ArrayList<>(currentLines)));
                    currentLines.clear();
                }

                oldStart = parseIntOrDefault(matcher.group(1), 1);
                oldLines = parseIntOrDefault(matcher.group(2), 1);
                newStart = parseIntOrDefault(matcher.group(3), 1);
                newLines = parseIntOrDefault(matcher.group(4), 1);
                oldLine = oldStart;
                newLine = newStart;
                inHunk = true;
            } else if (inHunk && !line.isEmpty()) {
                char prefix = line.charAt(0);
                if (prefix == ' ') {
                    currentLines.add(new DiffLine(LineType.CONTEXT, oldLine, newLine, line));
                    oldLine++;
                    newLine++;
                } else if (prefix == '+') {
                    currentLines.add(new DiffLine(LineType.ADDED, 0, newLine, line));
                    newLine++;
                } else if (prefix == '-') {
                    currentLines.add(new DiffLine(LineType.DELETED, oldLine, 0, line));
                    oldLine++;
                }
                // Ignore "\ No newline at end of file" and other non-content lines.
            }
        }

        if (inHunk && !currentLines.isEmpty()) {
            blocks.add(new DiffBlock(
                    fileName, oldStart, newStart,
                    oldLines, newLines,
                    buildHeader(oldStart, oldLines, newStart, newLines),
                    new ArrayList<>(currentLines)));
        }

        return blocks;
    }

    /**
     * Builds a unified diff hunk header string.
     */
    private String buildHeader(int oldStart, int oldLines, int newStart, int newLines) {
        return "@@ -" + oldStart + "," + oldLines + " +" + newStart + "," + newLines + " @@";
    }

    /**
     * Safely parses an integer from a string, returning a default value if parsing fails.
     */
    private int parseIntOrDefault(String value, int defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}

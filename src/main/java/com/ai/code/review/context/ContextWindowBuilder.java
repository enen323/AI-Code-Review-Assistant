package com.ai.code.review.context;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.ContextWindow;
import com.ai.code.review.contract.DiffBlock;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Builds surrounding-text {@link ContextWindow}s for a changed file, one window
 * per diff hunk.
 *
 * Line numbers are expressed in the file's own line space: new lines for
 * ADDED/MODIFIED/RENAMED and old lines for DELETED. Windows are clamped to the
 * real file bounds and never fabricate lines; {@link ContextWindow#truncated()}
 * is set when the requested context was clamped or the file exceeds the byte
 * budget.
 */
public class ContextWindowBuilder {

    private final GitDiffParser diffParser;
    private final ReviewLimits limits;

    public ContextWindowBuilder(GitDiffParser diffParser, ReviewLimits limits) {
        this.diffParser = diffParser;
        this.limits = limits;
    }

    /**
     * @param file   the changed file (with content loaded)
     * @param before lines of context to include before the hunk
     * @param after  lines of context to include after the hunk
     * @return one window per hunk, or empty when the file has no content
     */
    public List<ContextWindow> buildWindows(ChangedFile file, int before, int after) {
        if (file == null) {
            return List.of();
        }
        List<DiffBlock> blocks = diffParser.parseDiff(filePath(file), file.diffContent());
        if (blocks.isEmpty()) {
            return List.of();
        }
        String content = content(file);
        if (content == null) {
            return List.of();
        }

        List<String> fileLines = content.lines().toList();
        if (fileLines.isEmpty()) {
            return List.of();
        }

        boolean oversized = content.getBytes(StandardCharsets.UTF_8).length > limits.maxFileBytes();
        String windowPath = filePath(file);
        List<ContextWindow> windows = new ArrayList<>(blocks.size());

        for (DiffBlock block : blocks) {
            int anchorStart;
            int anchorEnd;
            if (file.changeType() == ChangeType.DELETED) {
                anchorStart = block.oldStartLine();
                anchorEnd = block.oldStartLine() + block.oldLines() - 1;
            } else if (block.newLines() > 0) {
                anchorStart = block.newStartLine();
                anchorEnd = block.newStartLine() + block.newLines() - 1;
            } else {
                // Pure-deletion hunk in a modified/renamed file has no new lines;
                // anchor the zero-width deletion point in the new-file line space.
                anchorStart = block.newStartLine();
                anchorEnd = block.newStartLine();
            }

            int start = Math.max(anchorStart - before, 1);
            int end = Math.min(anchorEnd + after, fileLines.size());
            boolean clamped = start > anchorStart - before || end < anchorEnd + after;

            List<String> lines = new ArrayList<>();
            for (int i = start; i <= end; i++) {
                lines.add(fileLines.get(i - 1));
            }
            windows.add(new ContextWindow(windowPath, start, end, lines,
                    clamped || oversized || file.truncated()));
        }

        return windows;
    }

    private String filePath(ChangedFile file) {
        return file.changeType() == ChangeType.DELETED ? file.oldPath() : file.newPath();
    }

    private String content(ChangedFile file) {
        return file.changeType() == ChangeType.DELETED ? file.oldContent() : file.newContent();
    }
}

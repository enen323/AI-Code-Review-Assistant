package com.ai.code.review.agent;

import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.ContextWindow;
import com.ai.code.review.contract.RelatedFile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Renders the F-04 context into agent prompts, bounded in one place.
 *
 * Surrounding source windows and related-file contents are the largest inputs a
 * prompt can carry ({@code review.max-file-bytes} times
 * {@code review.max-related-files}), so each section is capped by
 * {@code review.agent.max-context-chars} and anything dropped is marked explicitly.
 */
@Component
public class PromptContext {

    public static final int DEFAULT_MAX_CONTEXT_CHARS = 20_000;
    private static final String TRUNCATED = "\u2026 truncated\n";

    private final int maxChars;

    public PromptContext(@Value("${review.agent.max-context-chars:20000}") int maxChars) {
        this.maxChars = maxChars > 0 ? maxChars : DEFAULT_MAX_CONTEXT_CHARS;
    }

    /**
     * The surrounding source of the changed regions, one block per context window
     * with its file path and line numbers. Empty when the context has no window.
     */
    public String surroundingCode(CodeContext context) {
        if (context == null || context.contextWindows() == null || context.contextWindows().isEmpty()) {
            return "";
        }
        Section section = new Section("## Surrounding Code\n");
        for (ContextWindow window : context.contextWindows()) {
            section.append("### " + window.filePath() + ":" + window.startLine()
                    + "-" + window.endLine() + "\n");
            List<String> lines = window.lines() == null ? List.of() : window.lines();
            for (int i = 0; i < lines.size(); i++) {
                section.append((window.startLine() + i) + ": " + lines.get(i) + "\n");
            }
        }
        return section.finish();
    }

    /**
     * The related files with their path and content. Empty when there is none.
     */
    public String relatedFiles(CodeContext context) {
        if (context == null || context.relatedFiles() == null || context.relatedFiles().isEmpty()) {
            return "";
        }
        Section section = new Section("## Related files\n");
        for (RelatedFile file : context.relatedFiles()) {
            section.append("### " + file.filePath() + " (" + file.relation() + ")\n");
            if (file.content() != null) {
                section.append("```\n" + file.content() + "\n```\n");
            }
            if (file.truncated()) {
                section.append("(content truncated by the context builder)\n");
            }
        }
        return section.finish();
    }

    /** A prompt section that stops rendering once the configured limit is reached. */
    private final class Section {

        private final StringBuilder text = new StringBuilder();
        private boolean truncated;

        Section(String heading) {
            append(heading);
        }

        void append(String chunk) {
            if (truncated) {
                return;
            }
            int room = maxChars - text.length();
            if (chunk.length() <= room) {
                text.append(chunk);
                return;
            }
            if (room > 0) {
                text.append(chunk, 0, room);
            }
            truncated = true;
        }

        String finish() {
            if (!truncated) {
                return text.append("\n").toString();
            }
            int keep = Math.max(0, Math.min(text.length(), maxChars - TRUNCATED.length()));
            return text.substring(0, keep) + TRUNCATED;
        }
    }
}

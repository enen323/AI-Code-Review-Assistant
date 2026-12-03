package com.ai.code.review.contract;

/**
 * A file changed in a merge request.
 *
 * {@code oldContent}/{@code newContent} may be null for files not yet read;
 * deleted files must distinguish an empty string from an unread null.
 */
public record ChangedFile(
    String oldPath,
    String newPath,
    ChangeType changeType,
    int additions,
    int deletions,
    String diffContent,
    String oldContent,
    String newContent,
    boolean truncated
) {
    /** Temporary compatibility accessor; removed in Task 5 after callers migrate. */
    public String filePath() {
        return newPath;
    }

    /** Temporary compatibility constructor; removed in Task 5 after callers migrate. */
    public ChangedFile(String filePath, ChangeType changeType, int additions, int deletions, String diffContent) {
        this(filePath, filePath, changeType, additions, deletions, diffContent, null, null, false);
    }
}

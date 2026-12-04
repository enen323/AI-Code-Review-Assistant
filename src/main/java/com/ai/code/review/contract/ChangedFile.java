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
    /** The target-side path; the path every prompt, finding and comment uses. */
    public String filePath() {
        return newPath;
    }
}

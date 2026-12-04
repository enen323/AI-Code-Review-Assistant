package com.ai.code.review.scm.gitlab;

import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.PublishedComment;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * JDBC adapter for {@link CommentPublicationStore}, persisting published
 * comments in {@code comment_publications} keyed by
 * {@code (repository_id, merge_request_id, source_sha, finding_key)}.
 */
public class CommentPublicationRepository implements CommentPublicationStore {

    private final JdbcTemplate jdbcTemplate;

    public CommentPublicationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<PublishedComment> findPublished(String repositoryId, int mergeRequestId, String sourceSha) {
        return jdbcTemplate.query(
                "SELECT repository_id, merge_request_id, source_sha, finding_key, kind, discussion_id, note_id "
                        + "FROM comment_publications "
                        + "WHERE repository_id = ? AND merge_request_id = ? AND source_sha = ?",
                (rs, i) -> new PublishedComment(
                        rs.getString("repository_id"),
                        rs.getInt("merge_request_id"),
                        rs.getString("source_sha"),
                        rs.getString("finding_key"),
                        rs.getString("kind"),
                        rs.getString("discussion_id"),
                        rs.getString("note_id")),
                repositoryId, mergeRequestId, sourceSha);
    }

    @Override
    public void markPublished(PublishedComment comment) {
        // Portable upsert: H2 (the repository test database) supports ON CONFLICT
        // DO NOTHING but not DO UPDATE, so insert if absent then update the ids.
        // A re-run can never hard-fail on the unique key.
        int inserted = jdbcTemplate.update(
                "INSERT INTO comment_publications "
                        + "(repository_id, merge_request_id, source_sha, finding_key, kind, discussion_id, note_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING",
                comment.repositoryId(), comment.mergeRequestId(), comment.sourceSha(),
                comment.findingKey(), comment.kind(), comment.discussionId(), comment.noteId());
        if (inserted == 0) {
            jdbcTemplate.update(
                    "UPDATE comment_publications "
                            + "SET kind = ?, discussion_id = ?, note_id = ?, updated_at = NOW() "
                            + "WHERE repository_id = ? AND merge_request_id = ? AND source_sha = ? AND finding_key = ?",
                    comment.kind(), comment.discussionId(), comment.noteId(),
                    comment.repositoryId(), comment.mergeRequestId(), comment.sourceSha(),
                    comment.findingKey());
        }
    }
}

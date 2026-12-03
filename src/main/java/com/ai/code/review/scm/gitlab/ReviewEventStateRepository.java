package com.ai.code.review.scm.gitlab;

import com.ai.code.review.contract.ReviewEventState;
import com.ai.code.review.contract.ReviewEventStore;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.function.Supplier;

/**
 * JDBC adapter for {@link ReviewEventStore}, persisting the latest accepted
 * source SHA and review status per merge request in {@code review_event_state}.
 */
public class ReviewEventStateRepository implements ReviewEventStore {

    private final JdbcTemplate jdbcTemplate;

    public ReviewEventStateRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    @Transactional
    public boolean claim(String repositoryId, int mergeRequestId, String sourceSha,
                         Supplier<String> currentHeadSupplier) {
        ensureRow(repositoryId, mergeRequestId);

        RowState row = lockRow(repositoryId, mergeRequestId);

        String currentHead = currentHeadSupplier.get();
        if (currentHead != null && !currentHead.equals(sourceSha)) {
            return false;
        }

        boolean sameAcceptedSha = row.sourceSha() != null && row.sourceSha().equals(sourceSha)
                && (ReviewEventState.IN_PROGRESS.name().equals(row.status())
                    || ReviewEventState.SUCCEEDED.name().equals(row.status()));
        if (sameAcceptedSha) {
            return false;
        }

        jdbcTemplate.update(
                "UPDATE review_event_state "
                        + "SET source_sha = ?, status = ?, summary_comment_id = NULL, diagnostic = NULL, updated_at = NOW() "
                        + "WHERE repository_id = ? AND merge_request_id = ?",
                sourceSha, ReviewEventState.IN_PROGRESS.name(), repositoryId, mergeRequestId);
        return true;
    }

    @Override
    public void markSucceeded(String repositoryId, int mergeRequestId, String sourceSha,
                              Long summaryCommentId, String diagnostic) {
        jdbcTemplate.update(
                "UPDATE review_event_state "
                        + "SET status = ?, summary_comment_id = ?, diagnostic = ?, updated_at = NOW() "
                        + "WHERE repository_id = ? AND merge_request_id = ? AND source_sha = ?",
                ReviewEventState.SUCCEEDED.name(), summaryCommentId, diagnostic,
                repositoryId, mergeRequestId, sourceSha);
    }

    @Override
    public void markFailed(String repositoryId, int mergeRequestId, String sourceSha, String diagnostic) {
        jdbcTemplate.update(
                "UPDATE review_event_state "
                        + "SET status = ?, diagnostic = ?, updated_at = NOW() "
                        + "WHERE repository_id = ? AND merge_request_id = ? AND source_sha = ?",
                ReviewEventState.FAILED.name(), diagnostic, repositoryId, mergeRequestId, sourceSha);
    }

    @Override
    public void markStale(String repositoryId, int mergeRequestId, String sourceSha) {
        jdbcTemplate.update(
                "UPDATE review_event_state "
                        + "SET status = ?, updated_at = NOW() "
                        + "WHERE repository_id = ? AND merge_request_id = ? AND source_sha = ?",
                ReviewEventState.STALE.name(), repositoryId, mergeRequestId, sourceSha);
    }

    private void ensureRow(String repositoryId, int mergeRequestId) {
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            Savepoint savepoint = connection.setSavepoint();
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO review_event_state "
                            + "(repository_id, merge_request_id, source_sha, status, created_at, updated_at) "
                            + "VALUES (?, ?, NULL, NULL, NOW(), NOW())")) {
                statement.setString(1, repositoryId);
                statement.setInt(2, mergeRequestId);
                statement.executeUpdate();
            } catch (SQLException e) {
                if (!"23505".equals(e.getSQLState())) {
                    throw e;
                }
                // Unique-constraint violation. A plain INSERT would abort the whole
                // transaction on PostgreSQL, so recover via savepoint and continue to FOR UPDATE.
                connection.rollback(savepoint);
            } finally {
                connection.releaseSavepoint(savepoint);
            }
            return null;
        });
    }

    private RowState lockRow(String repositoryId, int mergeRequestId) {
        return jdbcTemplate.queryForObject(
                "SELECT source_sha, status FROM review_event_state "
                        + "WHERE repository_id = ? AND merge_request_id = ? FOR UPDATE",
                (rs, i) -> new RowState(rs.getString(1), rs.getString(2)),
                repositoryId, mergeRequestId);
    }

    private record RowState(String sourceSha, String status) {}
}

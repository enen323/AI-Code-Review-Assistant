package com.ai.code.review.scm.gitlab;

import com.ai.code.review.contract.ReviewEventState;
import com.ai.code.review.contract.ReviewEventStore;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.function.Supplier;

/**
 * JDBC adapter for {@link ReviewEventStore}, persisting the latest accepted
 * source SHA and review status per merge request in {@code review_event_state}.
 */
public class ReviewEventStateRepository implements ReviewEventStore {

    /** An {@code IN_PROGRESS} claim older than this is treated as abandoned and may be retried. */
    public static final Duration DEFAULT_MAX_IN_PROGRESS = Duration.ofMinutes(30);

    private final JdbcTemplate jdbcTemplate;
    private final Duration maxInProgress;

    public ReviewEventStateRepository(JdbcTemplate jdbcTemplate, Duration maxInProgress) {
        this.jdbcTemplate = jdbcTemplate;
        this.maxInProgress = maxInProgress;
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

        boolean inProgress = ReviewEventState.IN_PROGRESS.name().equals(row.status());
        // A crashed, deployed-over or force-killed worker leaves the row IN_PROGRESS forever;
        // without an age bound the merge request would never be reviewed again.
        boolean abandoned = inProgress && row.updatedAt() != null && row.now() != null
                && Duration.between(row.updatedAt().toInstant(), row.now().toInstant())
                        .compareTo(maxInProgress) > 0;
        boolean sameAcceptedSha = row.sourceSha() != null && row.sourceSha().equals(sourceSha)
                && (ReviewEventState.SUCCEEDED.name().equals(row.status())
                    || (inProgress && !abandoned));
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
        // NOW() comes from the database so the claim age never depends on this JVM's clock.
        return jdbcTemplate.queryForObject(
                "SELECT source_sha, status, updated_at, NOW() FROM review_event_state "
                        + "WHERE repository_id = ? AND merge_request_id = ? FOR UPDATE",
                (rs, i) -> new RowState(rs.getString(1), rs.getString(2),
                        rs.getTimestamp(3), rs.getTimestamp(4)),
                repositoryId, mergeRequestId);
    }

    private record RowState(String sourceSha, String status, Timestamp updatedAt, Timestamp now) {}
}

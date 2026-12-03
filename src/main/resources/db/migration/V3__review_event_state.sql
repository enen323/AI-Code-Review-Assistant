-- Review event state: one row per merge request, holding the latest accepted
-- source SHA, processing status and the published summary comment id.
CREATE TABLE IF NOT EXISTS review_event_state (
    repository_id      VARCHAR(255) NOT NULL,
    merge_request_id   INTEGER NOT NULL,
    source_sha         VARCHAR(255),
    status             VARCHAR(50),
    summary_comment_id BIGINT,
    diagnostic         TEXT,
    created_at         TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    updated_at         TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    CONSTRAINT uq_review_event_state_mr UNIQUE (repository_id, merge_request_id)
);

-- Published line comments per merge request source SHA, used to resume
-- interrupted publications without reposting findings.
CREATE TABLE IF NOT EXISTS comment_publications (
    id                BIGSERIAL PRIMARY KEY,
    repository_id     VARCHAR(255) NOT NULL,
    merge_request_id  INTEGER NOT NULL,
    source_sha        VARCHAR(255) NOT NULL,
    finding_key       VARCHAR(512) NOT NULL,
    kind              VARCHAR(32) NOT NULL,
    discussion_id     VARCHAR(255),
    note_id           VARCHAR(255),
    created_at        TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    updated_at        TIMESTAMP WITH TIME ZONE DEFAULT NOW(),
    CONSTRAINT uq_comment_publications UNIQUE (repository_id, merge_request_id, source_sha, finding_key)
);

CREATE INDEX IF NOT EXISTS idx_comment_publications_lookup
    ON comment_publications (repository_id, merge_request_id, source_sha);

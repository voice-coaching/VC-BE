CREATE TABLE news_direct_attempts (
    attempt_id uuid PRIMARY KEY,
    session_id bigint NOT NULL UNIQUE REFERENCES training_sessions(id) ON DELETE CASCADE,
    recording_id bigint NOT NULL UNIQUE REFERENCES voice_recordings(id) ON DELETE CASCADE,
    analysis_id bigint NOT NULL UNIQUE REFERENCES analysis_results(id) ON DELETE CASCADE,
    owner_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    content_id bigint NOT NULL REFERENCES practice_contents(id) ON DELETE CASCADE,
    sentence_index integer NOT NULL CHECK (sentence_index >= 0),
    history_claim varchar(43) NOT NULL,
    script_sha256 varchar(64) NOT NULL CHECK (script_sha256 ~ '^[0-9a-f]{64}$'),
    audio_sha256 varchar(64) NOT NULL CHECK (audio_sha256 ~ '^[0-9a-f]{64}$'),
    job_id uuid UNIQUE,
    state varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','COMPLETED','FAILED')),
    result_json jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    next_check_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_news_direct_pending ON news_direct_attempts(next_check_at) WHERE state='PENDING';

-- Preserve only unambiguous, proven historical links. Conflicting historical claims require review.
CREATE INDEX ix_direct_history_links_claim ON direct_analysis_history_links(job_id,claim_sha256);
CREATE TABLE direct_analysis_history_owners (
    job_id uuid PRIMARY KEY REFERENCES direct_analysis_history(job_id) ON DELETE CASCADE,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE
);
INSERT INTO direct_analysis_history_owners(job_id,user_id)
SELECT h.job_id,min(l.user_id)
FROM direct_analysis_history h
JOIN direct_analysis_history_links l ON l.job_id=h.job_id AND l.claim_sha256=h.claim_sha256
JOIN users u ON u.id=l.user_id
GROUP BY h.job_id HAVING count(*)=1;

-- Phase 6: the remaining features move onto the cloud's own tables.

-- Rate limits shared by every server (a fixed window per key). Old windows are deleted by a background job.
CREATE TABLE rate_hits (
    key          text NOT NULL CHECK (length(key) <= 120),
    window_start timestamptz NOT NULL,
    hits         int  NOT NULL DEFAULT 0,
    PRIMARY KEY (key, window_start)
);
CREATE INDEX rate_hits_age ON rate_hits (window_start);

-- Background jobs that must run on one server at a time hold a short lease, renewed while they run.
CREATE TABLE job_leases (
    name   text PRIMARY KEY,
    holder text NOT NULL,
    until  timestamptz NOT NULL
);

-- AI: the comment that comes with a thumbs up/down; conversations now belong to a website account or a staff member.
ALTER TABLE ai_messages ADD COLUMN feedback text NOT NULL DEFAULT '' CHECK (length(feedback) <= 500);
COMMENT ON COLUMN ai_conversations.owner IS '''acct:<account id>'' (website) or ''staff:<staff id>'' (an app)';

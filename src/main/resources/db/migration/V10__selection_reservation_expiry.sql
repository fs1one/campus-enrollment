-- Two-phase reservation: a PENDING ticket may hold a seat that must be released on timeout.
ALTER TABLE selection_requests ADD COLUMN expires_at TIMESTAMP(6) NULL;

-- The sweeper scans by (state, expires_at); the queue queries stay on the primary key.
CREATE INDEX ix_requests_expiry ON selection_requests (state, expires_at);

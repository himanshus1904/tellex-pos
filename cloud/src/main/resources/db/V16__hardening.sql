-- Phase 7 hardening.
-- Sign-in codes: a cap per phone per day and an hourly ceiling across Tellex (SMS cost) are counted by time.
CREATE INDEX otp_time_idx ON otp_requests (created_at);
-- Old sign-in rows are cleaned up every hour; these make that cheap.
CREATE INDEX sessions_expiry_idx ON sessions (expires_at);
CREATE INDEX staff_sessions_active_idx ON staff_sessions (last_active);
CREATE INDEX approvals_expiry_idx ON approvals (expires_at);
CREATE INDEX device_codes_expiry_idx ON device_codes (expires_at);

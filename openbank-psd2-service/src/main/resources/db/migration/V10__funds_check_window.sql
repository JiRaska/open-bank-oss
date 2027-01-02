-- #15016: the limits on questions about available funds (PSD2 Art. 65), one row per consent for its current 24 hours.
-- It holds only what the limits need. A job deletes rows whose 24 hours are over. Who asked and when is in ais_access.
-- Rollback: DROP TABLE funds_check_window; nothing else reads it. Every consent then starts a new allowance.
CREATE TABLE funds_check_window (
    consent_id         UUID PRIMARY KEY,
    window_start       TIMESTAMPTZ NOT NULL,
    questions          INTEGER     NOT NULL,
    -- How often the answer was "no" to a smaller amount than every "no" before it in this window.
    narrowing_refusals INTEGER     NOT NULL,
    lowest_refused     NUMERIC(20, 2)
);

CREATE INDEX idx_funds_check_window_start ON funds_check_window (window_start);

-- #15016: questions about available funds (PSD2 Art. 65) and what was answered. The limits per consent count here.
-- Rollback: DROP TABLE funds_check; nothing else reads it. The questions of the last 24 hours are then forgotten,
-- so every consent starts a new allowance.
CREATE TABLE funds_check (
    id         UUID PRIMARY KEY,
    consent_id UUID         NOT NULL,
    tpp_id     VARCHAR(512) NOT NULL,
    amount     NUMERIC      NOT NULL,
    -- NULL: no answer was given.
    covered    BOOLEAN,
    -- A "no" to a smaller amount than every other "no" in the 24 hours before it.
    narrowing  BOOLEAN      NOT NULL DEFAULT FALSE,
    asked_at   TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_funds_check_window ON funds_check (consent_id, asked_at);

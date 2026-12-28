-- #15724: an MT103 that sanctions screening stopped needs a person. This table
-- records the stop, so that its compliance case is opened and a cleared message can go on.
--
-- One row per stop. A HOLD is written together with the outbox event that asks aml-service for its case,
-- and `review` numbers the holds of one message: it is part of the case's key, so a decision counts
-- only for this row. A REJECT is written before its case is opened, so a failed call is repeated; its
-- `alert_detail` and `matched_entity` are kept only until then. The findings are stored as hashes.
-- `held_event` is the event of a HOLD, kept until aml-service reports the case, because the outbox and the
-- topic forget it after a week: until then it is sent again.
--
-- created_by and created_by_person name who created the message: they may not decide its hold (ADR-0374).
-- NULL when the creator is not stored.
--
-- release_window_started_at restarts the retry deadline of a message that a person let go on. NULL
-- means "since created_at".
--
-- Messages that are VALIDATED when this runs get no row, so no alert, sweep or decision touches them.
--
-- ROLLBACK, only after the service version that uses them is gone:
--   DROP TABLE swift_screening_cases;
--   ALTER TABLE swift_messages DROP COLUMN release_window_started_at;
--   ALTER TABLE swift_messages DROP COLUMN created_by;
--   ALTER TABLE swift_messages DROP COLUMN created_by_person;

ALTER TABLE swift_messages ADD COLUMN release_window_started_at TIMESTAMPTZ;
ALTER TABLE swift_messages ADD COLUMN created_by VARCHAR(255);
ALTER TABLE swift_messages ADD COLUMN created_by_person VARCHAR(255);

CREATE TABLE swift_screening_cases (
    id             UUID        PRIMARY KEY,
    message_id     UUID        NOT NULL REFERENCES swift_messages (id),
    verdict        VARCHAR(8)  NOT NULL CHECK (verdict IN ('HOLD', 'REJECT')),
    alert_code     VARCHAR(64) NOT NULL,
    risk_level     VARCHAR(16) NOT NULL,
    alert_detail   TEXT,
    matched_entity TEXT,
    findings       TEXT        NOT NULL,
    review         INTEGER     CHECK (review >= 1),
    created_at     TIMESTAMPTZ NOT NULL,
    held_event     TEXT,
    case_opened_at TIMESTAMPTZ,
    case_attempts  INTEGER     NOT NULL DEFAULT 0,
    case_next_at   TIMESTAMPTZ NOT NULL,
    decision       VARCHAR(8)  CHECK (decision IN ('CLEARED', 'BLOCKED')),
    decided_at     TIMESTAMPTZ,
    CONSTRAINT ck_swift_screening_cases_decision CHECK ((decision IS NULL) = (decided_at IS NULL)),
    CONSTRAINT ck_swift_screening_cases_review CHECK ((verdict = 'HOLD') = (review IS NOT NULL)),
    CONSTRAINT ck_swift_screening_cases_held_event
        CHECK (verdict = 'REJECT' OR case_opened_at IS NOT NULL OR held_event IS NOT NULL),
    CONSTRAINT uq_swift_screening_cases_review UNIQUE (message_id, review)
);

CREATE INDEX idx_swift_screening_cases_message ON swift_screening_cases (message_id);
CREATE INDEX idx_swift_screening_cases_unopened ON swift_screening_cases (case_next_at)
    WHERE case_opened_at IS NULL AND decision IS NULL;

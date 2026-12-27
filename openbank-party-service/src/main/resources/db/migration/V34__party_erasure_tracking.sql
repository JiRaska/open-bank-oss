-- #15755: what must be true before a party is erased, and what every service did afterwards.
--
-- V34 follows V33 (the scan_status default). Release V32 and V33 first: Flyway refuses a lower version after a higher one.
--
-- Rollback: DROP TABLE party_erasure_outcomes, party_erasure_requests, party_erasure_holds;
-- An older release ignores the tables. Dropping party_erasure_holds loses active legal holds, so
-- export it first.

CREATE TABLE party_erasure_holds (
    hold_id     UUID         PRIMARY KEY,
    party_id    UUID         NOT NULL REFERENCES parties (party_id),
    reason      VARCHAR(40)  NOT NULL,
    -- A case or file number. Never the facts of the case.
    reference   VARCHAR(100) NOT NULL,
    placed_by   VARCHAR(255) NOT NULL,
    placed_at   TIMESTAMPTZ  NOT NULL,
    released_by VARCHAR(255),
    released_at TIMESTAMPTZ,
    CONSTRAINT ck_party_erasure_holds_release CHECK ((released_by IS NULL) = (released_at IS NULL))
);
CREATE INDEX idx_party_erasure_holds_active ON party_erasure_holds (party_id) WHERE released_at IS NULL;

CREATE TABLE party_erasure_requests (
    party_id          UUID        PRIMARY KEY REFERENCES parties (party_id),
    erased_at         TIMESTAMPTZ NOT NULL,
    -- Comma-separated services that had to answer when this erasure ran. A service that starts to
    -- answer later is not counted as missing for older erasures.
    expected_services TEXT        NOT NULL
);

-- One row per answer. A repeated erasure adds rows, so what the first one deleted stays on record.
CREATE TABLE party_erasure_outcomes (
    party_id         UUID         NOT NULL,
    service          VARCHAR(100) NOT NULL,
    erased_at        TIMESTAMPTZ  NOT NULL,
    reported_at      TIMESTAMPTZ  NOT NULL,
    pending_decision BOOLEAN      NOT NULL,
    items            TEXT         NOT NULL,
    PRIMARY KEY (party_id, service, erased_at)
);

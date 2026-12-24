-- #15016: AIS access limit (RTS (EU) 2018/389 Art. 36(5)(b)) and transaction-list cursors.
-- Rollback: DROP TABLE ais_transaction_page; DROP TABLE ais_access; nothing else reads them. Dropping
-- ais_access forgets the accesses of the last 24 hours, so every consent starts a new allowance.
CREATE TABLE ais_access (
    id          UUID PRIMARY KEY,
    consent_id  UUID         NOT NULL,
    tpp_id      VARCHAR(512) NOT NULL,
    resource    VARCHAR(80)  NOT NULL,
    psu_present BOOLEAN      NOT NULL,
    accessed_at TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_ais_access_window ON ais_access (consent_id, resource, accessed_at);

CREATE TABLE ais_transaction_page (
    cursor         UUID PRIMARY KEY,
    consent_id     UUID        NOT NULL,
    tpp_id         VARCHAR(512) NOT NULL,
    account_id     UUID        NOT NULL,
    date_from      DATE,
    date_to        DATE,
    booking_status VARCHAR(16) NOT NULL,
    page_size      INTEGER     NOT NULL,
    next_offset    INTEGER     NOT NULL,
    -- Initiation time of the last entry delivered; newer rows are not part of this list.
    not_after      TIMESTAMPTZ,
    -- Set when the list is opened and copied to every later page.
    expires_at     TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_ais_transaction_page_consent ON ais_transaction_page (consent_id, expires_at);

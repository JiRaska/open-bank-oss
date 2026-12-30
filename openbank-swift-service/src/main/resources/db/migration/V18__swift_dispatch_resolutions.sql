-- #15724: an MT103 that is VALIDATED with a scheme claim may have been sent, and nobody knows until the
-- scheme is asked. One person records the scheme's answer with its evidence, a different person decides.
--
-- scheme_dispatched_at binds the answer to one submission. A decided row never changes and no row is ever
-- deleted: it is the record of who said what, and on which evidence. unrelated_debits lists the debits that
-- look like the payment and that the decider found to be other ones, each with a reason.
--
-- The *_person columns hold the person id behind each account (token claim person_id), so that two accounts of
-- one person do not count as two people.
--
-- ROLLBACK, only under a reviewed plan because the rows are an audit record, and after the service
-- version that uses them is gone:
--   DROP TABLE swift_dispatch_resolutions;
--   DROP FUNCTION swift_dispatch_resolutions_final();

CREATE TABLE swift_dispatch_resolutions (
    id                   UUID         PRIMARY KEY,
    message_id           UUID         NOT NULL REFERENCES swift_messages (id),
    answer               VARCHAR(16)  NOT NULL CHECK (answer IN ('SENT', 'NOT_SENT', 'REFUSED')),
    evidence_reference   VARCHAR(500) NOT NULL,
    scheme_dispatched_at TIMESTAMPTZ  NOT NULL,
    status               VARCHAR(8)   NOT NULL CHECK (status IN ('PROPOSED', 'APPROVED', 'DECLINED')),
    proposed_by          VARCHAR(255) NOT NULL,
    proposed_by_person   VARCHAR(255) NOT NULL,
    proposed_at          TIMESTAMPTZ  NOT NULL,
    propose_key          VARCHAR(128) NOT NULL CONSTRAINT uq_swift_dispatch_resolutions_propose_key UNIQUE,
    decided_by           VARCHAR(255),
    decided_by_person    VARCHAR(255),
    decided_at           TIMESTAMPTZ,
    decision_note        VARCHAR(500),
    unrelated_debits     JSONB        NOT NULL DEFAULT '[]',
    CONSTRAINT ck_swift_dispatch_resolutions_decided CHECK (
        (status = 'PROPOSED') = (decided_by IS NULL)
        AND (decided_by IS NULL) = (decided_by_person IS NULL)
        AND (decided_by IS NULL) = (decided_at IS NULL)
        AND (decided_by IS NULL) = (decision_note IS NULL)
    ),
    CONSTRAINT ck_swift_dispatch_resolutions_unrelated CHECK (unrelated_debits = '[]' OR status = 'APPROVED'),
    CONSTRAINT ck_swift_dispatch_resolutions_four_eyes CHECK (
        decided_by IS NULL OR (decided_by <> proposed_by AND decided_by_person <> proposed_by_person)
    )
);

CREATE UNIQUE INDEX uq_swift_dispatch_resolutions_open ON swift_dispatch_resolutions (message_id)
    WHERE status = 'PROPOSED';
CREATE INDEX idx_swift_dispatch_resolutions_message ON swift_dispatch_resolutions (message_id, proposed_at);

CREATE FUNCTION swift_dispatch_resolutions_final() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'a decided swift_dispatch_resolutions row is final, and none is deleted';
END
$$ LANGUAGE plpgsql;

CREATE TRIGGER swift_dispatch_resolutions_no_rewrite
    BEFORE UPDATE ON swift_dispatch_resolutions
    FOR EACH ROW WHEN (OLD.status <> 'PROPOSED') EXECUTE FUNCTION swift_dispatch_resolutions_final();

CREATE TRIGGER swift_dispatch_resolutions_no_delete
    BEFORE DELETE ON swift_dispatch_resolutions
    FOR EACH ROW EXECUTE FUNCTION swift_dispatch_resolutions_final();

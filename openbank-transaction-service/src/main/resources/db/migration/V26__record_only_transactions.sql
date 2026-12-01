-- ADR-0392 (#17821): record-only transactions for journals a producer already posted to the ledger.
-- Both columns are NULL on every transaction this service posted itself. Additive and nullable, so
-- older binaries ignore them.
ALTER TABLE transactions ADD COLUMN record_only_producer VARCHAR(16);
ALTER TABLE transactions ADD COLUMN ledger_journal_id UUID;

ALTER TABLE transactions ADD CONSTRAINT ck_transactions_record_only_producer
    CHECK (record_only_producer IS NULL OR record_only_producer IN ('INTEREST', 'BILLING', 'SETTLEMENT'));
ALTER TABLE transactions ADD CONSTRAINT ck_transactions_record_only_pair
    CHECK ((record_only_producer IS NULL) = (ledger_journal_id IS NULL));

-- The producer and journal are stored immutably: a record-only row can never be re-attributed.
CREATE FUNCTION guard_transaction_record_only_identity() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.record_only_producer, NEW.ledger_journal_id)
        IS DISTINCT FROM (OLD.record_only_producer, OLD.ledger_journal_id) THEN
        RAISE EXCEPTION 'Record-only producer and journal are immutable';
    END IF;
    RETURN NEW;
END;
$$;

-- PostgreSQL clones row triggers onto existing and future attached partitions.
CREATE TRIGGER guard_transaction_record_only_identity
BEFORE UPDATE ON transactions
FOR EACH ROW EXECUTE FUNCTION guard_transaction_record_only_identity();

-- Idempotency is the COMPOSITE (producer, transactionId): the idempotency key is
-- record-only:<producer>:<transactionId>. This claim makes the transactionId itself unique across
-- producers (and across booking-date partitions, which a unique index on the partitioned table
-- cannot), so a second producer's insert of the same id fails here and is answered 409, never
-- stored next to or over the first.
CREATE TABLE record_only_transaction_ids (
    transaction_id UUID NOT NULL,
    producer VARCHAR(16) NOT NULL,
    booking_date DATE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT pk_record_only_transaction_ids PRIMARY KEY (transaction_id)
);

CREATE FUNCTION claim_record_only_transaction_id() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.record_only_producer IS NOT NULL THEN
        INSERT INTO record_only_transaction_ids (transaction_id, producer, booking_date)
        VALUES (NEW.id, NEW.record_only_producer, NEW.booking_date);
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER claim_record_only_transaction_id
BEFORE INSERT ON transactions
FOR EACH ROW EXECUTE FUNCTION claim_record_only_transaction_id();

-- Rollback: before any record-only row exists, DROP TRIGGER guard_transaction_record_only_identity
-- and claim_record_only_transaction_id ON transactions, DROP both functions, DROP TABLE
-- record_only_transaction_ids, then drop both constraints and both columns. After a record-only row exists, retain the columns and trigger
-- (they are statement evidence, ADR-0035) and roll back the application only: older binaries
-- ignore the columns and simply stop accepting record-only calls.

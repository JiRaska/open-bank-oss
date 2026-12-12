-- ADR-0403 D5: the additive ML-DSA-87 half of a product IR revision signature.
-- Both columns are NULL on a classical-only revision (every row written before this migration) and
-- both set on a dual revision; the V16 immutability trigger still forbids UPDATE and DELETE, so a
-- half can never be added to, or stripped from, a row after it was written.
-- Rollback: ALTER TABLE catalog_revision_ir_signatures DROP CONSTRAINT
--           catalog_revision_ir_signatures_ml_dsa_pair, DROP COLUMN ml_dsa_signature,
--           DROP COLUMN ml_dsa_key_id; safe only while no row carries an ML-DSA half (dropping
--           one would make that revision verify BROKEN under the data-derived cutover).

ALTER TABLE catalog_revision_ir_signatures
    ADD COLUMN ml_dsa_key_id VARCHAR(128),
    ADD COLUMN ml_dsa_signature TEXT,
    ADD CONSTRAINT catalog_revision_ir_signatures_ml_dsa_pair
        CHECK ((ml_dsa_key_id IS NULL) = (ml_dsa_signature IS NULL));

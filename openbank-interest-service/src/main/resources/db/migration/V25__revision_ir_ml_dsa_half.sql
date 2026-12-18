-- ADR-0403 D5 (#18533): keep the ML-DSA-87 half of a dual-signed product IR revision with interest's
-- immutable local copy, so a copy re-read after a restart is verified with the half it was fetched with.
-- Both NULL on every classical-only revision (all rows before this migration). The existing
-- immutability trigger covers every column, so the half is immutable after insert like the rest.
ALTER TABLE interest_product_revision_ir ADD COLUMN ml_dsa_key_id TEXT;
ALTER TABLE interest_product_revision_ir ADD COLUMN ml_dsa_signature TEXT;
ALTER TABLE interest_product_revision_ir ADD CONSTRAINT interest_product_revision_ir_ml_dsa_pair
    CHECK ((ml_dsa_key_id IS NULL) = (ml_dsa_signature IS NULL));
-- Rollback: deploy the preceding application first (it ignores these columns); keep the nullable
-- columns. Dropping them discards stored ML-DSA halves for good: the stored row is found before the
-- catalog is asked and is immutable, so a dual-required revision would then be refused permanently,
-- never re-fetched. A drop needs an explicit decision and a plan for those rows.

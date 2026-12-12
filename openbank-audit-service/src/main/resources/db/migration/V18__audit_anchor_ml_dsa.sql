-- ADR-0403 D5: the additive ML-DSA-87 half of a dual-signed audit anchor.
-- Both columns are nullable and default NULL, so every existing (classical-only) anchor row is
-- unchanged and keeps verifying exactly as before; the anchor digest is not redefined.
-- Rollback: ALTER TABLE audit_anchor DROP COLUMN ml_dsa_key_id, DROP COLUMN ml_dsa_signature;
-- safe only while no dual anchor has been captured (dropping them later destroys that evidence).
ALTER TABLE audit_anchor
    ADD COLUMN ml_dsa_signature TEXT NULL,
    ADD COLUMN ml_dsa_key_id    TEXT NULL;

ALTER TABLE audit_anchor
    ADD CONSTRAINT audit_anchor_ml_dsa_pair
    CHECK ((ml_dsa_signature IS NULL) = (ml_dsa_key_id IS NULL));

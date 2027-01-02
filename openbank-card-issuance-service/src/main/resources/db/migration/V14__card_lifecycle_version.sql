-- SPDX-License-Identifier: Apache-2.0
-- A return to ACTIVE is a different revision. Never infer freshness from status alone.
ALTER TABLE cards ADD COLUMN lifecycle_version BIGINT NOT NULL DEFAULT 0;

-- Hibernate advances @Version on a managed write. An old binary in a rolling deployment,
-- a bulk erasure or a maintenance statement must invalidate the same approval as well.
CREATE FUNCTION bump_card_lifecycle_version() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    NEW.lifecycle_version := OLD.lifecycle_version + 1;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_card_lifecycle_version
    BEFORE UPDATE ON cards
    FOR EACH ROW EXECUTE FUNCTION bump_card_lifecycle_version();

-- Rollback after removing version-aware writers and expiring the queue:
-- DROP TRIGGER trg_card_lifecycle_version ON cards;
-- DROP FUNCTION bump_card_lifecycle_version();
-- ALTER TABLE cards DROP COLUMN lifecycle_version;

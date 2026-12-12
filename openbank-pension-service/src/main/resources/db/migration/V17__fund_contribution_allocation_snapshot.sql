-- Preserve contribution identity and the exact decision provenance before fund-register writes.
-- Existing plans remain replayable; these nullable/additive fields do not rewrite their rows.
-- Rollback: stop fund placement and all retries before dropping these columns. Never drop while
-- a saved order plan may still be replayed.
ALTER TABLE pension_fund_order_plans
    ADD COLUMN order_keys JSONB NOT NULL DEFAULT '[]'::jsonb,
    ADD COLUMN contribution_snapshot JSONB,
    ADD COLUMN contribution_provenance_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN'
        CHECK (contribution_provenance_status IN ('KNOWN', 'UNKNOWN'));

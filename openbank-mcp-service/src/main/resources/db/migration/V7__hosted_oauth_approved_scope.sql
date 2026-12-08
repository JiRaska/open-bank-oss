-- SPDX-License-Identifier: AGPL-3.0-only
-- Existing families retain their original balance-only authority.
-- Rollback: disable hosted proposals and keep this column until enhanced families expire.
ALTER TABLE mcp_hosted_vendor_families
    ADD COLUMN approved_scope text NOT NULL DEFAULT 'mcp:balance:read',
    ADD CONSTRAINT ck_mcp_hosted_vendor_approved_scope
        CHECK (approved_scope IN ('mcp:balance:read', 'mcp:balance:read mcp:payment:propose'));

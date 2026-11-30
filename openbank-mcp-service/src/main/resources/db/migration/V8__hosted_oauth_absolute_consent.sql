-- SPDX-License-Identifier: AGPL-3.0-only
-- Older rows keep their existing refresh behavior.
-- Rollback: disable independent consent and retain the nullable column during the downgrade.
-- Revoke affected grant families before dropping the column in a new migration.
ALTER TABLE mcp_hosted_vendor_families ADD COLUMN consent_expires_at TIMESTAMPTZ;

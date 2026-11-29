-- SPDX-License-Identifier: AGPL-3.0-only
-- Older rows keep their existing refresh behavior. Application code can roll back with this
-- nullable column present. Revoke independently approved families before downgrading.
ALTER TABLE mcp_hosted_vendor_families ADD COLUMN consent_expires_at TIMESTAMPTZ;

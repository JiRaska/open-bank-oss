-- SPDX-License-Identifier: Apache-2.0
-- Record the exact profile approved by the customer. Prior hosted credentials remain read-only.
-- Rollback: disable new hosted proposal consent, revoke its families, and retain populated
-- columns through their original expiry before removing them in a subsequent migration.
ALTER TABLE mcp_connect_requests
    ADD COLUMN hosted_grant_lifecycle TEXT,
    ADD COLUMN hosted_refresh_last_used_at TIMESTAMPTZ,
    ADD CONSTRAINT mcp_hosted_lifecycle_shape CHECK (
        ((hosted_grant_lifecycle IS NULL) = (hosted_refresh_last_used_at IS NULL)) AND
        (hosted_grant_lifecycle IS NULL OR
            (hosted_refresh_sha256 IS NOT NULL AND (
                (hosted_grant_lifecycle = 'hosted_read_90d' AND
                 scopes = ARRAY['mcp:hosted:read:90d', 'openid']::text[]) OR
                (hosted_grant_lifecycle = 'hosted_read_propose_90d' AND
                 scopes = ARRAY['mcp:hosted:read-propose:90d', 'mcp:payment:propose', 'openid']::text[])
            ))) AND
        (hosted_refresh_last_used_at IS NULL OR
            (hosted_refresh_sha256 IS NOT NULL AND hosted_refresh_last_used_at >= activated_at
             AND hosted_refresh_last_used_at < grant_valid_until))
    );

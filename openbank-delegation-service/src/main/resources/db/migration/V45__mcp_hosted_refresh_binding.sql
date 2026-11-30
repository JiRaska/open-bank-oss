-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-- See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

-- Rolling a credential locks the same row as connection revocation.
-- Rollback: disable hosted absolute lifetime and retain these columns while any affected
-- connections exist. Revoke those connections before dropping the columns in a new migration.
ALTER TABLE mcp_connect_requests
    ADD COLUMN hosted_refresh_subject VARCHAR(255),
    ADD COLUMN hosted_refresh_sha256 CHAR(64) UNIQUE,
    ADD CONSTRAINT mcp_hosted_refresh_shape CHECK (
        (hosted_refresh_subject IS NULL AND hosted_refresh_sha256 IS NULL)
        OR (
            hosted_refresh_subject IS NOT NULL AND hosted_refresh_subject <> ''
            AND hosted_refresh_sha256 IS NOT NULL AND hosted_refresh_sha256 ~ '^[0-9a-f]{64}$'
            AND connection_id IS NOT NULL AND par_jkt IS NOT NULL
            AND grant_valid_until - activated_at = interval '2160 hours'
        )
    );

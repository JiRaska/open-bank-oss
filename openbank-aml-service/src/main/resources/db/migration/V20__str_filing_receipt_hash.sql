-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

-- Optional evidence of an STR filing with FAÚ: the hex SHA-256 of the receipt document.
-- The FILED evidence itself (reference, filed_at, recording officer) is already enforced by
-- ck_aml_str_filed (V13). The new column is NULL on every existing row, so the format CHECK
-- holds for all of them and is added as a normal (validated) constraint.
-- Rollback: ALTER TABLE aml_str DROP CONSTRAINT ck_aml_str_receipt_sha256;
--           ALTER TABLE aml_str DROP COLUMN filing_receipt_sha256;
ALTER TABLE aml_str ADD COLUMN filing_receipt_sha256 VARCHAR(64);
ALTER TABLE aml_str ADD CONSTRAINT ck_aml_str_receipt_sha256
    CHECK (filing_receipt_sha256 IS NULL OR filing_receipt_sha256 ~ '^[0-9a-f]{64}$');

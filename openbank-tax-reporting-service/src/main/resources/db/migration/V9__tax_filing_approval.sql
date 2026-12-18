-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- §38d withholding filing gains a maker-checker step: ASSEMBLED -> APPROVED -> FILED.
-- The approver must differ from the assembler; the domain enforces it (403) and this CHECK is the
-- second line, so no write path can record a self-approval. approved_hash is the SHA-256 of the
-- canonical figures the approver attested; filing is refused if they no longer match.
--
-- Rows already FILED before this migration carry no approval; they stay valid (the CHECKs below
-- only bind when the approval columns are set).
--
-- Rollback:
--   ALTER TABLE tax_filing DROP CONSTRAINT chk_tax_filing_approver_not_assembler;
--   ALTER TABLE tax_filing DROP CONSTRAINT chk_tax_filing_approval_complete;
--   ALTER TABLE tax_filing DROP CONSTRAINT chk_tax_filing_status;
--   UPDATE tax_filing SET status = 'ASSEMBLED' WHERE status = 'APPROVED';
--   ALTER TABLE tax_filing ADD CONSTRAINT chk_tax_filing_status
--       CHECK (status IN ('OPEN', 'ASSEMBLED', 'FILED'));
--   ALTER TABLE tax_filing DROP COLUMN approved_hash, DROP COLUMN approved_by, DROP COLUMN approved_at;
ALTER TABLE tax_filing
    ADD COLUMN approved_at   TIMESTAMPTZ,
    ADD COLUMN approved_by   VARCHAR(255),
    ADD COLUMN approved_hash VARCHAR(64);

ALTER TABLE tax_filing DROP CONSTRAINT chk_tax_filing_status;
ALTER TABLE tax_filing ADD CONSTRAINT chk_tax_filing_status
    CHECK (status IN ('OPEN', 'ASSEMBLED', 'APPROVED', 'FILED'));

ALTER TABLE tax_filing ADD CONSTRAINT chk_tax_filing_approver_not_assembler
    CHECK (approved_by IS NULL OR assembled_by IS NULL OR approved_by <> assembled_by);

-- An APPROVED row must say who approved what.
ALTER TABLE tax_filing ADD CONSTRAINT chk_tax_filing_approval_complete
    CHECK (status <> 'APPROVED' OR (approved_by IS NOT NULL AND approved_at IS NOT NULL AND approved_hash IS NOT NULL));

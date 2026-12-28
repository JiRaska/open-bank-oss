-- SPDX-License-Identifier: Apache-2.0
-- REVIEW ONLY: not on the Flyway classpath. Candidate for the bank ledger only (#20341).
-- Move into an unused migration version only after Chart, Accounting and Risk approve.
-- Execute in one migration transaction. A collision on code OR id must stop adoption.
-- No activation, backfill, history rewrite, sub-account assignment or client credit.
INSERT INTO gl_accounts (id, code, name, type, currency_code, parent_id, is_leaf, is_enabled)
VALUES (
    'a0000000-0000-0000-0000-000000002210',
    '2210',
    'Factoring - Retained Purchase Price Payable',
    'LIABILITY',
    'CZK',
    NULL,
    TRUE,
    FALSE
);

-- Rollback before commit: ROLLBACK. After commit keep the disabled row and the immutable
-- audit history. Any subsequent activation or suspension requires a separate reviewed change.

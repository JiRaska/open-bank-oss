-- SPDX-License-Identifier: Apache-2.0
-- Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
--
-- ADR-0352 §9 (product-IR decision mode): freeze the capitalised GROSS with the claim.
--
-- capitalize() claims its accrual set (and, since V13, the tax profile) before posting to the ledger,
-- and a retry of a claimed set completes it under the amount-blind idempotency key. The gross itself was
-- re-derived on every attempt. That was safe while one rounding rule decided it; with
-- `decision-mode: ir` the gross may come from the pinned revision's IR, so a mode change (or an IR refusal)
-- between a crashed attempt and its retry could change the gross the retry commits while the ledger
-- replays the original journal, or stall the recovery. The decided gross is now written with the claim
-- and replayed on retry, exactly like claimed_taxpayer_type & co. (#1355).
--
-- NULL until an accrual is claimed, and NULL for a claim already in flight at deploy: capitalizeSet then
-- re-derives the gross as before, which is the pre-V23 behaviour.

ALTER TABLE interest_accruals
    ADD COLUMN claimed_gross_amount NUMERIC(20, 6);

-- Rollback:
--   ALTER TABLE interest_accruals DROP COLUMN claimed_gross_amount;
-- Safe: the column is an advisory snapshot read only on a capitalize() retry; dropping it reverts to
-- re-deriving the gross on retry (the pre-V23 behaviour). Roll the code back first.

-- SPDX-License-Identifier: Apache-2.0
-- ADR-0403 D3 step 2: a v2 approval receipt carries a second signature, ML-DSA-87, over the same
-- signing input as the ES256 one. `signed_body` already holds the exact signed JCS (which names
-- `mlDsaKid`), so the raw ML-DSA signature (base64url) is the only new datum. NULL for every v1
-- receipt, including all receipts signed before the operator flips openbank.delegation.receipt.format.
-- Additive and nullable: no rewrite, no lock beyond the catalog update. The V62 immutability trigger
-- already refuses every UPDATE of a SIGNED row, so this column is frozen once the row is SIGNED.
-- Rollback: set openbank.delegation.receipt.format=v1 (new receipts are v1 again); keep the column,
-- since a stored v2 receipt is evidence and its ML-DSA half is needed to re-verify it.
ALTER TABLE delegation_approval_receipts ADD COLUMN ml_dsa_signature TEXT;

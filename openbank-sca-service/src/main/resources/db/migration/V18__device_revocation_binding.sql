-- SPDX-License-Identifier: Apache-2.0
-- #19204: a customer revoking their own device approves it with a DEVICE_REVOCATION challenge whose
-- device-signed payload binds the exact device being revoked. Nullable and additive: every existing
-- row and every other purpose leaves it null, so there is no backfill. No foreign key: the challenge
-- may name a device that does not exist, and the revocation then answers 404 without spending it.
-- purpose is VARCHAR(50) with no CHECK (V1), so the new value needs no constraint change.
-- Rollback: roll the binary back first, after deleting or expiring DEVICE_REVOCATION challenges (the
-- older ScaPurpose enum cannot read them); then ALTER TABLE sca_challenges DROP COLUMN dynamic_device_id.
ALTER TABLE sca_challenges ADD COLUMN dynamic_device_id UUID;

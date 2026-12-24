-- SPDX-License-Identifier: Apache-2.0
-- #15016: psd2-service looks a TPP up by the organizationIdentifier of its certificate
-- (ETSI TS 119 495: PSD + country + authority + number). V1's sandbox ids have another format, so no
-- certificate can match them. These are the synthetic TPPs that can.
--
-- Added only where V1's sandbox TPP is still active: an environment that removed or blocked that one
-- gets no other synthetic TPP. Ids come from the sequence the service itself allocates from, see V7.
--
-- Rollback: DELETE FROM tpp_entries WHERE tpp_id IN ('PSDCZ-CNB-SANDBOX001', 'PSDCZ-CNB-SANDBOX002');
INSERT INTO tpp_entries (id, tpp_id, name, country_code, nca, roles, status, registered_at, updated_at)
SELECT nextval('tpp_entries_seq'), seed.tpp_id, seed.name, 'CZ', 'CNB', seed.roles, 'ACTIVE', NOW(), NOW()
FROM (VALUES
    ('PSDCZ-CNB-SANDBOX001', 'OpenBank Sandbox TPP', 'AISP,PISP'),
    ('PSDCZ-CNB-SANDBOX002', 'OpenBank Sandbox AISP', 'AISP')
) AS seed (tpp_id, name, roles)
WHERE EXISTS (SELECT 1 FROM tpp_entries WHERE tpp_id = 'CZ-CNB-SANDBOX-001' AND status = 'ACTIVE')
ON CONFLICT (tpp_id) DO NOTHING;

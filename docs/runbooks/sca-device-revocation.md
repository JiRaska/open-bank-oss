# SCA credential revocation

Use `DELETE /api/v1/sca/parties/{partyId}/devices/{deviceId}` to revoke a credential.
The device id comes from the party's device listing. Customers must own that party;
an unresolved customer is refused even if its token also has the API role. The existing
money-path four-eyes requirement applies when both authorization and four-eyes enforcement
are enabled. The latter is a separate opt-in; deployment must not be inferred from an OPA
allow decision. Follow [the SCA operator approval flow](sca-operator-approvals.md).

A customer's own request arrives through customer-edge, under the edge's machine identity. It must
carry `X-SCA-Challenge-Id` with a `DEVICE_REVOCATION` challenge that customer approved for that
device. The challenge is spent in the revocation transaction, and no staff checker is involved. For
staff the header is ignored. Customer tokens and all other machine identities get 403. No edge route
or app screen exists yet; when built, the edge must take the party from the caller's token and never
from the request. A refused challenge revokes nothing:

| Answer | Meaning | What to do |
|---|---|---|
| 400 | header missing or malformed, or not approved (`SCA_CHALLENGE_PENDING` while undecided) | approve the challenge, or raise a new one |
| 403 | the caller is neither staff nor the verified customer edge | check `azp` and `preferred_username` of the token |
| 404 | device or challenge unknown to this party | check the device listing |
| 409 | challenge already used, or approved for another device or purpose | query `revokedAt`, then raise a new one |
| 422 | challenge expired | raise a new one |

A device enrolled less than 72 hours ago cannot approve. A customer whose only device is lost or
that new needs a staff revocation, after the normal identity check.

A 204 response means revocation, cancellation of that credential's unconsumed pending or
completed approvals, and the `DEVICE_REVOKED` outbox event committed together. Repeating
the request returns 204 without another event. An already consumed operation is not reversed.
If consumption races with revocation, the challenge row serializes the two: consumption
can win before revocation, but cannot use a cancelled challenge afterward.

The decision writer and revocation acquire the credential lock before a challenge lock.
Revocation increments cancelled challenges' optimistic versions so an earlier verifier
cannot overwrite cancellation. Keep this order when extending either path. The step-up path
locks all of the party's credentials in id order first, then the challenge it spends.

Public keys and signed decisions remain as evidence. Re-enrollment cannot reactivate a
revoked credential. Replacement uses a new credential and normal enrollment controls.
This endpoint does not implement identity recovery, revoke customer-edge WebAuthn
credentials, or invalidate unrelated login sessions.

## Rollout and rollback

V18 adds the nullable `dynamic_device_id`. Rolling back past it deletes nothing. Keep the column,
the challenge rows and their signed decisions. The older binary cannot read the purpose
`DEVICE_REVOCATION`, and it loads every unexpired `PENDING` challenge of a party in
`GET /api/v1/sca/parties/{partyId}/challenges/pending`, so one open revocation challenge breaks
that list for the party.

1. Stop the callers that raise `DEVICE_REVOCATION` challenges. sca-service has no switch for one
   purpose, so this happens at the caller. No caller in this repository raises them today.
2. Wait until the open ones have expired (300 seconds after the last one). This must return 0:

   ```sql
   SELECT count(*) FROM sca_challenges
   WHERE purpose = 'DEVICE_REVOCATION' AND expires_at > CURRENT_TIMESTAMP;
   ```

3. Roll back the binary together with its policy bundle.

Completed, denied and expired rows stay. The older binary reads one only when a request names that
challenge id, and that request then fails. The same holds for older pods during a rolling update,
so let callers raise the purpose only after every pod runs the new binary.

Apply additive Flyway V13 and replace all SCA writers before enabling revocation traffic.
Old binaries do not check the marker and must not receive decisions after a revocation.
Retain both the marker and index on rollback. After any credential has been revoked,
restore only a binary that enforces revocation; an older one reauthorizes the keys.

For a lost response, query the device's `revokedAt` and outbox event before retrying.
A broker acknowledgement is not proof of audit ingestion: inspect the audit store separately.
If the outbox write fails, credential and challenge changes roll back too. Fix the cause
and retry; do not directly update the marker or delete retained evidence.

`ScaDeviceRevocationIT` drives real HTTP with PostgreSQL, including cancellation, ownership,
idempotency, concurrent decision submission and an injected audit failure.
`ScaDeviceRevocationStepUpIT` covers the step-up: linking, single use, races and rollback.
`ScaLifecycleSafetyIT` checks that a stale verifier cannot undo cancellation.
`ScaFourEyesFlowIT` additionally runs enforced authorization over real HTTP with the generated
deployment OPA bundle and PostgreSQL. It exercises distinct maker/checker identities,
target substitution and replay. A live approval-flow drill remains necessary.

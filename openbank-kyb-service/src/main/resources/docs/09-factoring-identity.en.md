# Verify a business for a factoring inquiry

Factoring calls `GET /api/v1/kyb/factoring-identities/{partyId}` before it displays limits on a
company record. Use the entity's party UUID. A representative's personal account, an invoice label
or the ID of a company absorbed in a merger cannot establish the relationship.

## Which caller and which evidence

Only the verified factoring service account with `ROLE_API` and an OPA grant for
`kyb.factoring-identity.read` may perform this lookup. The bank employee's session stays with
factoring. Delegation continues to use its own statutory representation check.

KYB looks for exactly one case for the entity and exactly one linked case for the registration.
The case must be active, its monitoring revision synchronised, activation unblocked and exit incomplete.
The verified, active registry extract must match a valid Czech IČO. The sandbox demo source is excluded
unless both `OPENBANK_KYB_DEMO_ENTITY_ENABLED` and `OPENBANK_KYB_DEMO_ENTITY_FACTORING_EVIDENCE` are on.
Only the sandbox may set them. The demo company still has to pass every other check.
KYB then asks the party directory for that same active, unmerged entity with approved KYC, the
matching legal type and the exact Czech registration. It reads the case again after that call.
If the evidence or extract changed during the lookup, the first answer is discarded.

## Interpret the result

| Response | Operator action |
| --- | --- |
| 200 | The response contains only `partyId`, `evidenceId`, `debtorIco`, `verifiedAt` and `version`. The time is the update time of the case revision. Retain leading zeroes. Recheck on the next inquiry. |
| 401 or 403 | Check the service token, client binding, API role and policy bundle. Keep the existing identity restrictions. |
| 404 | No unique current attestation. In the authorised case workflow check for mergers, duplicate registrations, stale monitoring and withdrawn evidence. |
| 503 | The issuer could not complete its checks. Check the directory dependency and retry the read after recovery. Keep exposure hidden. |

The endpoint marks replies `no-store`. Keep tokens, registration numbers and case records out of
incident messages. The evidence grants no credit authority. The supplier facility mapping remains
in factoring. See the [factoring operator procedure](../../../../../openbank-factoring-service/src/main/resources/docs/01-overview.en.md).

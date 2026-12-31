# Approval maker provenance

The shared approval contract records `makerActorKind` at request creation and returns that stored value on reads. Valid kinds are `HUMAN`, `AI_AGENT`, `SERVICE_ACCOUNT`, `CUSTOMER_PARTY`, and `UNKNOWN`; records written before this field existed remain `UNKNOWN` rather than being reclassified from a display ID.

Classification uses the authenticated identity, not a user-controlled display prefix. An agent kind requires a trusted token subject identifying an agent. A service-account kind requires matching authenticated client and username claims. A customer-party kind is an authenticated human carrying the customer role. When provenance cannot be established, the stored kind remains unknown. This evidence does not relax the separate maker/checker authorization check.

## Staff proposals and reviewed native requests (#20857)

Authenticate each reviewer on the owning service. A UI reference carries a
target, no staff identity. Read both the principal and verified person from
the security identity. Reject missing or ambiguous identity, weak authentication,
machine credentials and a second login for the original person. Persist the
verified maker in the approval store and compare it within the atomic decision.
Service-local action names prevent using an ID from another queue.

| Record | Bound material | Successful independent vote |
|---|---|---|
| Lifecycle | Target UUID, action, reason, actor, nonce and domain revision | Claim once and apply the conditional transition with native restrictions. |
| Unsigned payment | Rail-specific typed order digest and action | Return AWAITING_SIGNATURE. Require separate transaction signing and domain admission before release. |
| Paused native request | Existing action, creation timestamp, fingerprint and complete evidence | Approve one maker retry. Authorization and exact-command consumption run on that retry. |

An operator proposal uses a separate action prefix. The generic voting endpoint
refuses those proposals, including payment drafts whose digest the checker has to
reproduce from the complete order. Only the typed handler may decide one.
Legacy rows without person provenance are unavailable on the reviewed path.
A receipt from the approval store and the execution journal have different
failure boundaries. Reconcile a lost response at the owning aggregate before
proposing another change. Never auto-replay the business mutation.

The shared test suite exercises native enforcement, renamed principals, absent
person claims, stale evidence, both votes and replay. See ADR-0224 D7 for
the interactive channel and ADR-0223 D4 for service enrollment.


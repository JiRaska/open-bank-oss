<!-- SPDX-License-Identifier: Apache-2.0 -->
# Account restriction fence

The ledger refuses or gates debits on accounts that carry an account restriction (shared model:
`openbank-libs-restriction`; ADR-0397). It is the enforcement point inside the
journal's own transaction: `PanacheJournalRepository.save` and `saveReversal` both call
`RestrictionPostingFence` before any row is written. A journal written any other way would skip
the fence, so there is no other way.

## Enrolment

`PUT /api/v1/ledger/restrictions/{restrictionId}` (action `ledger.restriction.apply`, `ROLE_API`)
applies one complete, revisioned restriction snapshot. In one transaction it takes an advisory
lock on the restriction id and then on the account, evaluates the revision (`APPLY`, `DUPLICATE`,
`STALE`; same revision with other content is `409`), stores the snapshot, advances the account's
restriction revision and writes a `RestrictionProjected` outbox row. Nothing else enrolls an
account; no migration does. A `reasonCode` is refused (`400`): the reason stays with the owner.

Until the restriction owner's Keycloak client exists, the OPA policy denies this action to every
principal (`ledger_rest_ext.rego`).

## What a debit meets

```mermaid
flowchart TD
  D["Journal with a customer debit"] --> V{"Released forward tombstone?"}
  V -- "yes" --> X["Refuse (409)"]
  V -- "no, or a reversal" --> Q{"Account enrolled?"}
  Q -- "no: revocation lock + two lookups" --> OK["Post"]
  Q -- yes --> L["Take the account restriction lock, re-read"]
  L --> R{"Restrictions covering the pocket"}
  R -- "none or released" --> OK
  R -- "non-legal FULL or PENDING" --> X["Refuse (409)"]
  R -- "LEGAL, flag on" --> P{"Current permit for this exact posting?"}
  R -- "LEGAL, flag off" --> OK
  P -- yes --> C["Consume permit once"] --> OK
  P -- no --> X
```

- Non-legal LIMITED holds are not enforced here; Balance encumbers them. The ledger does no
  amount arithmetic.
- A non-legal FULL or PENDING block wins over a legal permit (stricter outcome wins).

## Inspection and permits

`GET /api/v1/ledger/restrictions/accounts/{accountId}` (action `ledger.restriction.inspect`)
returns `enrolled` and the current `revision`; an unenrolled account returns `200` with
`enrolled=false` and a null revision. It exposes no restriction terms or legal reason.

`POST /api/v1/ledger/restrictions/permits` (action `ledger.restriction.permit`) asks
`RestrictionPermitIssuer` for one permit for one net debit pocket of one posting. The request
carries Balance's reservation and verification references, actor, expiry, reviewed account
revision, amount, and the exact journal posting. `Idempotency-Key` must equal
`posting.idempotencyKey`, binding the permit request to that posting's stable request identity.
The ledger checks that the revision is current,
no restriction is PENDING, no forward revocation tombstone exists, and the reservation amount
equals the posting's sole positive net debit pocket. A NONE or REVOKED release therefore cannot be
re-permitted at a newer account revision; reversal permits skip the forward-release lookup. The
permit binds to the complete posting intent, while a reversal permit instead binds to the original
journal id. Idempotent replay also requires the stored `valid_until` to match at PostgreSQL
microsecond precision, so a changed expiry is refused and an expired permit cannot be revived by a
future-expiry replay. Each permit is claimed at most once per transaction and direction, and a
database trigger forbids un-claiming or deleting a permit. Any restriction change advances the
revision and invalidates every open permit. A refused issuance returns `409` with `issued=false`;
it does not create posting authority.

## Revocation and release

`POST /api/v1/ledger/restrictions/permits/{transactionId}/revocation?accountId=...&currency=...`
(action `ledger.restriction.revoke`) releases an expired, unconsumed forward permit on one
pocket. `Idempotency-Key` must equal the path `transactionId`. Under the per-account revocation
and restriction locks, the journal is checked first:
`BOOKED` means the transaction already posted, `OPEN` means a permit remains claimable,
`REVOKED` means it is now or was already revoked, and `NONE` means no forward permit exists.
`REVOKED` and `NONE` write an immutable revocation tombstone. The posting fence checks that
tombstone for every debit, including with legal enforcement off and on never-enrolled accounts,
so a released forward posting cannot book later. Reversals remain exempt.

The three new actions have no production grant. A future caller must use a dedicated Balance
machine identity, not the shared service client. Balance's protected-funds arithmetic and
maker/checker orchestration are separate activation prerequisites.

## Configuration

| Key | Default | Meaning |
| --- | --- | --- |
| `openbank.ledger.restriction.legal-enforcement-enabled` | `false` | Enforce LEGAL restrictions through permits. Keep `false` until Balance-funded permit issuance exists: without it, protected (unseizable) funds would be stopped too. Non-legal blocks are enforced regardless. |

## Operations

- Outbox event `RestrictionProjected` carries ids, revisions and the disposition only. Its
  disposition still reveals that a hold exists, so only internal reconciliation consumers may read
  it; no customer-facing service consumes it (tipping-off).
- Rows in `ledger_restriction`, `ledger_restriction_account` and `ledger_restriction_permit` are
  evidence: deletes are rejected by trigger. Roll back only to an application version that retains
  the revocation-aware posting fence, and never drop the rows. A pre-V55 fence does not read
  revocation tombstones and is not a supported rollback target after any tombstone exists; a full
  rollback then needs a separately reviewed database-enforced compatibility control.

## Who may call the restriction endpoints (#16324)

`ledger.restriction.inspect`, `ledger.restriction.permit` and `ledger.restriction.revoke` are
granted in `ledger_rest_ext.rego` to one principal only: `service-account-openbank-balance`, whose
token must also carry client id `openbank-balance`. Staff roles, the shared service client and other
service accounts are denied. `ledger.restriction.apply` is still granted to no principal; it lands
with the restriction owner's own identity. Revocation is flagged for four-eyes approval by policy.
Ledger runs four-eyes in advisory mode today, so it does not block Balance; before enforcement is
switched on, Balance's identity needs an exemption.

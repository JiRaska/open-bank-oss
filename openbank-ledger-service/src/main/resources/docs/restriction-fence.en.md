<!-- SPDX-License-Identifier: Apache-2.0 -->
# Account restriction fence

The ledger refuses or gates debits on accounts that carry an account restriction (shared model:
`openbank-libs-restriction`; legal-orders ADR, #17943). It is the enforcement point inside the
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
  D["Journal with a customer debit"] --> Q{"Account enrolled?"}
  Q -- "no: one primary-key lookup, no lock" --> OK["Post"]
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

## Permits

`RestrictionPermitIssuer` (in-process, no REST surface) issues a permit for one net debit pocket
of one posting, bound to the account's current restriction revision. A reversal permit binds to
the original journal id. Each permit is claimed at most once per transaction and direction, and a
database trigger forbids un-claiming or deleting a permit. Any restriction change advances the
revision and invalidates every open permit.

## Configuration

| Key | Default | Meaning |
| --- | --- | --- |
| `openbank.ledger.restriction.legal-enforcement-enabled` | `false` | Enforce LEGAL restrictions through permits. Keep `false` until Balance-funded permit issuance exists: without it, protected (unseizable) funds would be stopped too. Non-legal blocks are enforced regardless. |

## Operations

- Outbox event `RestrictionProjected` carries ids, revisions and the disposition only. Its
  disposition still reveals that a hold exists, so only internal reconciliation consumers may read
  it; no customer-facing service consumes it (tipping-off).
- Rows in `ledger_restriction`, `ledger_restriction_account` and `ledger_restriction_permit` are
  evidence: deletes are rejected by trigger. Roll back the application, never the rows.

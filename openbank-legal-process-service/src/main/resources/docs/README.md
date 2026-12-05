# openbank-legal-process-service

Intake of legal-process documents delivered to the bank's Czech data box (ISDS), and an operator
review queue. The service records, verifies and routes documents for **human** review. It
publishes no legal effect: no freeze, no posting, no reply to the sender.

## Flow

```mermaid
flowchart LR
  isds["ISDS ws1 (SOAP over TLS)"] -->|"list, signed download, signed delivery info"| poll["Mailbox poll (every 5 min)"]
  poll -->|"verify CMS signature and timestamp"| verifier["Signature verifier"]
  verifier --> store[("PostgreSQL: originals, checks, delivery versions")]
  recon["Daily reconciliation (90 days)"] --> poll
  operator["Legal staff"] -->|"OIDC token, legal role"| api["Review API /api/v1/legal-inbox"]
  api -->|"mailbox-scoped read, audited"| store
```

## What is trusted

- A signed original is **VERIFIED** only when its CMS signature is intact, its signer has a
  signing key usage, chains to the configured ISDS trust anchors and, when pins are configured,
  matches a pinned signer fingerprint. An attached RFC 3161 timestamp must verify too. Revocation
  is not checked; the recorded reason says so (`VERIFIED_NO_REVOCATION_CHECK`).
- Unverified content is never parsed. Its extraction is `MANUAL_REVIEW` with no metadata, and it
  never changes the legal delivery state.
- PRODUCTION refuses to start without trust anchors and signer pins.

## Legal delivery

Delivery info is re-fetched every 6 hours until final and every version is kept. The delivery
basis is `ACCEPTED` (login before the fiction), `FICTION` (10 days after delivery to the box,
Act 300/2008 Sb. §17(4), counted in Prague time, not shifted for weekends or holidays),
`UNDELIVERABLE` or `PENDING`. Whether this service's automated download itself counts as
acceptance is an open legal question and is not decided in code.

## Access

| Endpoint | Roles |
|---|---|
| List, detail, run history | any of `ROLE_LEGAL_INTAKE`, `_OFFICER`, `_APPROVER`, `_COUNSEL`, `_SUPERVISOR` |
| Download originals, extract | `ROLE_LEGAL_INTAKE`, `_OFFICER`, `_COUNSEL`, `_SUPERVISOR` |
| Assign to a team | `ROLE_LEGAL_INTAKE`, `_SUPERVISOR` |

Visible mailboxes are set by `legal.inbox.mailboxes`. Every read is audited in the same
transaction. OPA actions are `legal.inbox.*`, advisory until the policy and matrix grants land.

## Operations

Runbook: `docs/runbooks/legal-process-alerts.md`. Configuration and invariants: the service's
`CLAUDE.md`.

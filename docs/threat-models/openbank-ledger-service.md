<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-ledger-service

STRIDE/DFD threat model for the general-ledger bounded context, per ADR-0030 D2.
Money-path service. Reviewed in PR; referenced from ADR-0039.

- **Status:** Draft (lightweight, first pass for Phase B)
- **Last reviewed:** 2026-05-31
- **Owner:** ledger CODEOWNERS
- **Related ADRs:** ADR-0002 (hexagonal), ADR-0017 (Vault), ADR-0018 (OPA authz),
  ADR-0039 (ledger as golden source, balance as projection),
  ADR-0050 (regulatory-grade outbox dispatch — N1–N5)

## 1. Scope & assets

The ledger is the **golden source of truth for money** (ADR-0039). The double-entry journal is the
system of record from which all balances are projected. Compromise of its integrity is the highest-impact
failure in the platform.

Assets protected, in priority order:

1. **Journal integrity** — every posting is balanced (Σdebit = Σcredit per base currency) and immutable
   once `POSTED`. Corrections happen only by compensating reversal, never mutation.
2. **GL account structure** — chart of accounts, deposit-control accounts (2100–2103), FX-position
   accounts and regulatory-capital source accounts (6000–6060); their `type`/normal-side semantics.
3. **Sub-ledger dimension** (`subAccountId`, Phase B) — analytická evidence that lets GL control
   accounts tie out per customer (CNB zákon 563/1991 Sb., vyhláška 501/2002 Sb.).
4. **Trial balance / sub-ledger balances** — derived reporting that auditors and reconciliation rely on.
5. **Idempotency + outbox** — exactly-once posting and reliable event emission (ADR-0050).
6. **Frozen period evidence** — line-level statutory source for FINREP/COREP; V22 historical
   close hashes remain evidence anchors but do not contain reproducible lines.

## 2. Data-flow diagram (textual)

```
                     ┌────────────────────── trust boundary: ledger-service ─────────────────────┐
 [Operator / svc]    │                                                                            │
 ROLE_OPERATOR  ──1──┼─▶ REST (LedgerResource)  ──▶  LedgerService (use case)  ──▶  domain model  │
   JWT (Keycloak)    │      @RolesAllowed             validateBalance()             JournalEntry   │
                     │      (reads role-gated)        loadAndValidateGlAccounts()   .reverse()     │
                     │           │                          │                                      │
 [Reader / svc] ──2──┼─▶ GET journals / trial-balance       ▼                                      │
   JWT @RolesAllowed │                              PanacheJournalRepository ──▶ [Postgres]  ──3── │
                     │                                       │                   journal_entries   │
                     │                                       ▼                   journal_lines     │
                     │            ledger_outbox (same tx) ──▶ dispatcher ──▶ [Kafka] ──4──         │
                     │            key=aggregate_id, hdr ce-id/idempotency-key=event.id (ADR-0050)  │
                     └────────────────────────────────────────────────────────────────────────────┘
```

Trust boundaries crossed: (1) external caller → REST; (3) service → Postgres; (4) service → Kafka.
Domain layer has **zero** framework imports (ADR-0002), so business invariants are unit-testable in
isolation from transport/persistence.

## 3. STRIDE analysis

| # | Element | Threat (STRIDE) | Mitigation | Residual |
|---|---------|-----------------|------------|----------|
| S1 | REST in | **Spoofing** — caller forges identity to post journals | Bearer JWT (Keycloak); `@RolesAllowed("ROLE_OPERATOR")` on `postJournal`/`reverseJournal`; reads now `@RolesAllowed(SERVICE, AUDITOR, VIEWER, OPERATOR, ADMIN)` (no longer `@PermitAll` — K7); **OPA fine-grained authz now ENFORCED (ADR-0034 Phase 5, issue #266)** — `AUTHZ_ENFORCE=true` + sidecar deployed; every `@Authorize`-annotated action is deny-by-default unless an explicit `rest.rego`/`ledger_rest_ext.rego` reason fires. M2M rules gate on `input.principal.id == "service-account-openbank-services"` (a `HUMAN`-typed client_credentials identity — `AuthorizeInterceptor` never emits `principal.type == "SERVICE"`, PR #403 / `rules.yaml: authz_policy`), not a role or the unreachable SERVICE type | transaction/lending/settlement/balance-service **all share the single `openbank-services` Keycloak client** (ADR-0104 D3) — OPA cannot distinguish WHICH of the four is calling, only that SOME caller holds that client's token; a compromised credential for that shared client can post (`ledger.create`) and reverse (`ledger.reverse`) — *open, tracked below* |
| T1 | Journal posting | **Tampering** — unbalanced or asymmetric entry corrupts the books | `validateBalance()` enforces Σdebit=Σcredit **per base currency** in the domain; rejects on mismatch; covered by unit tests. **Second check in the database (ADR-0372, V44):** deferred constraint triggers refuse the COMMIT of any transaction that leaves a posted journal with fewer than two lines, more than `ledger_max_journal_lines()` lines, without both a debit and a credit side, or not netting to zero per `base_currency`, whoever the writer is; no override exists | Low — the domain check binds the service, the storage check binds every other writer on the connection |
| T2 | Sub-ledger dim | **Tampering** — `subAccountId` stamped on a non-deposit-control leg, polluting GL tie-out | `loadAndValidateGlAccounts` rejects `subAccountId` on any non-deposit-control account (`isDepositControl`, codes 2100–2103); unit-tested (accept 2100 / reject 1100) | Low |
| T3 | Persisted rows | **Tampering** — direct DB mutation of posted lines | App-only write path; posted entries immutable (corrections via reversal `copy()` preserving dimension); DB creds in Vault (ADR-0017); migrations forward-only Flyway. **Enforced by the database (ADR-0372, V44):** `BEFORE UPDATE/DELETE` and `BEFORE TRUNCATE` triggers refuse any rewrite of a posted journal row or of a line of a posted journal; the only update a posted row accepts is the measured lifecycle transition `POSTED → REVERSED` with `version + 1`. A line can be INSERTED only into a journal the same transaction wrote (or a `PENDING` one), so nothing is appended to a posted journal later and a reversal's lines cannot land on the original. A reviewed repair calls `ledger_declare_repair(reason)` in the same transaction and every rewritten row lands in the append-only `ledger_repair_audit` | **Not stopped:** a superuser, the table owner (`DISABLE TRIGGER`, `DROP TRIGGER`), `session_replication_role = replica`, partition `DETACH`/`DROP`. Flyway and the service still share one role, so the same credential that is refused can also declare a repair — that leaves a record, it does not need a second person. Tamper evidence for these cases stays with the closed-period anchors; the role split is the planned next step (ADR-0372) |
| R1 | All mutations | **Repudiation** — operator denies posting/reversal | `postedBy`/`reversedBy`/`createdBy` captured per entry; `entryNumber` monotone; reversal records `reason`; audit via outbox event stream | Strengthen with signed audit (ADR-0029 evidence bundle) — *planned* |
| I1 | Reads | **Information disclosure** — book-of-record / customer sub-ledger balances leak | Reads **now role-gated** to `SERVICE, AUDITOR, VIEWER, OPERATOR, ADMIN` (K7 — previously `@PermitAll`); `subAccountId` filter is server-side; no cross-customer enumeration endpoint; base `rest.rego` `operator-read-any`/`compliance-read-any` now ENFORCED on every `ledger.read`/`ledger.list` action | Role-coarse — per-tenant scoping still not resource-scoped for reads (no `party-self-service` equivalent on ledger reads; reads are role-gated, not tenant-gated) — *open* |
| I2 | Metrics / observability | **Information disclosure** — domain metrics leak PII or enable per-customer inference via high-cardinality labels | `DomainMetrics` enforces a low-cardinality tag contract: ledger postings are tagged only by `currency` + `type` (`posting`/`reversal`), the outbox-backlog gauge only by `service` — **never** an account id, IBAN, amount, party, or entry id (amounts belong in histograms, not labels). Increments happen **after** the posting commits and only for genuinely new entries (idempotent replays return early), so a replay cannot inflate counts. The backlog is a read-only `SELECT count(*) WHERE status IN ('PENDING','FAILED')` refreshed by a 10 s scheduled tick **on the event loop** — no scrape-thread DB access (`HR000068`-safe) and no new write path. `/q/metrics` is cluster-internal (not Ingress-exposed). | Low — labels bounded by ISO-4217 currency × a closed `type` set |
| D1 | Posting path | **DoS** — flood of postings / expensive trial-balance scans | Journal reads limit each cursor page in PostgreSQL before hydrating entries and lines; partial index on `(sub_account_id, base_currency)`; reactive non-blocking stack; per-service resource limits (k8s) | Rate-limiting at gateway — infra scope |
| D2 | Outbox relay | **DoS** — a poison row starves dispatch or an expired worker reopens a sent row | The atomic V2 claim selects one head per aggregate. Failures back off and reach terminal `DEAD` with an alert at the attempt cap. Acknowledgements require the current claim token. | The [ledger runbook](../runbooks/ledger-outbox-v2-cutover.md) quiesces old dispatchers before V2 activation and keeps an additive rollback path. |
| E1 | Roles | **Elevation** — reader triggers a posting | Mutations gated by `ROLE_OPERATOR`; read roles exclude write capability; no posting logic on read endpoints; **OPA enforce mode is now ON (ADR-0034 Phase 5)** — a call with no matching `allowed_reasons` (e.g. a compliance/viewer role attempting `ledger.create`) is 403'd by `data.openbank.rest.allow`'s default-deny, in addition to the `@RolesAllowed` outer gate | Two independent gates (RBAC + OPA) both currently key off the SAME role set (`ROLE_OPERATOR`/`ROLE_ADMIN`) — OPA does not yet add attribute-based conditions (e.g. tenant/value-band) beyond role membership for ledger writes — *open* |
| E2 | Attestation / year-close | **Elevation** — a SERVICE principal or a non-operator attests a fiscal year | `ledger.approve` (year-close attest) has **NO service-\* OPA grant**, and since #3765 the `operator-year-close-attest` rule also **excludes every `service-account-*` identity outright** (`not startswith(input.principal.id, "service-account-")`). That exclusion is what makes the "no M2M path" claim true: *absence of a service-\* rule was never sufficient* — the rule was role-only, and both `service-account-openbank-services` and `service-account-openbank-edge` are classified `HUMAN` while holding `ROLE_OPERATOR` in a realm, so `opa eval` against the deployed bundle returned `allow=true, reason="operator-year-close-attest"` for both. Measured before and after: the fix denies exactly `ledger.approve` for both service-accounts and changes no other decision, with staff (`ROLE_OPERATOR`/`ROLE_ADMIN`) still allowed. In-service four-eyes (draftedBy ≠ attestedBy, see §4) is a second, independent control on top | Low — two independent controls (OPA identity+role gate and in-service four-eyes) must both be defeated. **Was Medium until #3765**: a single compromised shared-client credential satisfied the OPA gate on its own |
| E3 | Close DRAFT / maker evidence | **Elevation** — an M2M journal writer creates the close DRAFT and is recorded as its maker | Close creation uses the dedicated `ledger.close.draft` action and `operator-ledger-close-draft` OPA reason, which requires operator/admin and excludes every `service-account-*` identity. Routine M2M posting remains narrowly allowed only on `ledger.create`; it cannot manufacture maker evidence. Regression tests cover both the shared service account denial and the staff operator allow decision | Low — RBAC plus the identity-aware OPA rule gate the maker action; freeze independently requires a distinct human checker |
| T4 | Outbox/Kafka | **Tampering** — downstream consumes a non-emitted, reordered or duplicated event | Transactional outbox (single DB tx with the posting); dispatch runs on the Vert.x event loop so it actually drains (ADR-0050 N1, was `HR000068`); **deterministic Kafka key = `aggregate_id`** preserves per-account order (N2); **`event.id` carried as `ce-id`/`idempotency-key` header** for consumer dedup (N3); idempotency key on posting dedupes retries | Schema-compat on event change (advisory gate); signed event provenance — *planned* |
| S2 | OIDC client secret | **Spoofing (shared-credential blast radius)** — ledger's `OIDC_CLIENT_SECRET` is projected from the **shared** Vault key `account-service` (all services reuse the single `openbank-services` Keycloak confidential client, see `gitops/components/ledger/oidc-externalsecret.yaml`). Compromise of that one Vault key would let an attacker mint bearer tokens accepted by **both** account-service and the ledger money path — a single secret is a single point of forgery across services. | Secret is Vault-projected (never in git/state); ExternalSecret `deletionPolicy: Retain`; the Keycloak client is **confidential** (not public), so the secret alone is required and it is access-controlled in Vault; `reverseJournal` additionally requires `ROLE_OPERATOR` (S1/E1). **Since #10486 step 1 this is no longer true of `postJournal`**, which admits `ROLE_API` so a per-service identity can post; a forged shared-client token (`ROLE_API`) is then stopped only by OPA's identity rules, and `service-ledger-post` DOES admit the shared principal — so for `ledger.create` the operator-role claim is no longer a second control (it never was in the live realm, where the shared account holds `ROLE_OPERATOR`, #10486). | **Shared-credential blast radius is accepted for sandbox only.** Tightening = a dedicated Vault path + per-service Keycloak client for ledger (planned, §5). **Production go-live requires the second money-path approver to explicitly sign off this residual** (ADR-0030). — *open* |

## 4. Key invariants (must never regress)

- A `JournalEntry` cannot reach `POSTED` unless balanced per base currency.
- `subAccountId` is permitted **only** on deposit-control legs (2100–2103).
- Posted entries are immutable; the only correction is a balanced reversal that preserves all dimensions.
- **Both of the above hold in the database too (ADR-0372, V44), and must keep holding there.** A new
  code path that updates a posted journal row beyond `POSTED → REVERSED, version + 1`, that
  updates or deletes a line of a posted journal, or that inserts a line into a journal another
  transaction posted, is refused by PostgreSQL with SQLSTATE `55000`; a posted journal that is
  unbalanced, one-sided or has fewer than two lines is refused at COMMIT with `23514`. A journal
  and all of its lines are written in one transaction. Do not widen the trigger to make
  such a path pass: correct it with a reversal, or — for a one-off data repair — declare it with
  `ledger_declare_repair(reason)` so it is logged. `ledger_repair_audit` is append-only and has no
  override.
- **Dedicated Factoring posting intents:** the verified Factoring identity may opt into the
  `/api/v1/journals/factoring` route. The ledger reserves its deterministic transaction identity,
  exact financial facts and posting date; the journal save transaction holds a shared lock on that
  reservation before any journal or outbox write. Historical replay through this route requires
  the original synthetic Factoring origin and matching journal facts. Existing generic routes
  retain their previous contract; they do not enforce this intent fence. A generic writer can
  commit the journal while a dedicated writer waits on its intent, then the dedicated request
  can return a conflict despite a posted journal. Thus the fence is not a global key-ownership or
  date-movement guarantee; a conflict requires reconciliation and does not prove absence. No date-move operation is enabled. A future
  move mechanism requires separately reviewed client migration, retirement of unfenced generic
  Factoring writers, and drainage of all old ledger processes and their in-flight transactions.
- **Period lock (#869):** once a fiscal year is `ATTESTED`, no posting **or reversal** may land in it
  (`LedgerService.requireOpenPeriod`, checked on `postJournal`/`reverseJournal` by `entryDate.year`,
  derived for a reversal from the original it preserves). A late posting into a sealed year would
  silently invalidate the attested trial-balance content hash; the lock makes that a 409, and the
  read-only re-verify endpoint (`GET /close/{year}/verify`) is the **detective** control that proves a
  sealed period is still hash-identical (or surfaces drift) without flipping state. Corrections to a
  closed year must be booked as an adjustment in the current open period.
- **Refusal codes (period lock, year lock):** the 409 for a posting into a FROZEN period carries
  `code=ACCOUNTING_PERIOD_FROZEN` and the ATTESTED-year 409 carries `code=ACCOUNTING_YEAR_CLOSED`, the
  same body field the day lock already uses. The change is additive and does not alter any decision:
  the lock still refuses exactly the same postings, the `error` text is unchanged, and the codes
  disclose nothing beyond the period label the message already contained. The risk it addresses is
  availability and integrity at the callers: an uncoded 409 is indistinguishable from an idempotency
  conflict, so a caller may retry a deterministic refusal forever or fail a whole job on it. A code is
  a classification aid, never an authorization signal; callers must not treat it as permission to
  re-date into another period.
- **Four-eyes year-close attestation (#869):** the attestor (checker) MUST differ from the draft
  author (maker, `YearCloseRecord.draftedBy` — recorded as the verified JWT subject on every
  create/refresh of the DRAFT). Enforced **fail-closed** in both `YearCloseService.attest` (409) and
  the domain `YearCloseRecord.attest` (a `check`, defense-in-depth): a self-attest is rejected, and a
  **null** `draftedBy` (a draft predating four-eyes tracking) can **never** be attested — it is a 409
  ("refresh it"), never a silent bypass. A four-eyes bypass would defeat segregation of duties on the
  statutory close, so a null or self-equal author always fails closed.
- Idempotency key ⇒ at-most-once posting per `(idempotencyKey, transactionId)`. Idempotent replay is
  checked **before** the period lock, so replaying an entry booked while the year was open stays
  idempotent even after the year is later attested.
- **No endpoint is `@PermitAll`** — read paths are role-gated and locked by `LedgerSecurityContractTest`.
- Outbox dispatch runs reactively on the event loop and is **single-writer** (`replicas: 1` + in-JVM
  `SKIP`); a posted row's event is published exactly once per successful tick or bounded to `DEAD` (ADR-0050).
- Domain-metric labels are **low-cardinality and PII-free** (currency + a closed `type` set; gauge by `service`);
  never an account id, IBAN, amount, party, or entry id (ADR-0077 cardinality contract).
- **Closed-period evidence:** a new freeze persists the re-verified lines, FROZEN status flip and
  `PeriodFrozen` outbox row in one transaction. The database rejects UPDATE/DELETE of persisted
  evidence. FINREP/COREP calls only `frozen-trial-balance`, which rejects DRAFT, missing and V22
  `HASH_ONLY` records; the operational endpoint may recompute those historical rows but is never a
  regulatory source. During rollout the count of `HASH_ONLY` frozen records is an explicit report
  availability gate. No backfill is automatic: historical reproduction needs a separately approved,
  controlled evidence-import procedure and cannot be inferred from mutable journals.
- **Regulatory year-to-date flow:** FINREP F02.00 uses January through the reporting month only.
  The frozen route requires every intervening monthly `LINES_V1` close, verifies each hash, and
  reconciles gross account/currency legs against that calendar year's journal range. Missing January
  fails even when no January posting exists. A frozen mid-month request is rejected before month
  normalization so later postings cannot leak into an earlier dated report. The separate mutable
  January-to-date route is for working previews only; prior fiscal years cannot enter the submission source.
- **Regulatory capital source integrity:** COREP reads only explicit 6000–6060 EQUITY accounts.
  Capital is never plugged as assets minus liabilities; each movement is a balanced, attributable
  journal subject to normal posting, idempotency, period-lock and frozen-evidence controls.

### Dedicated billing fee posting (ADR-0392, #17823)

The endpoint stays disabled by default. Both policy and code bind callers to the verified billing
machine. The API takes a pocket, fee class, currency and amount, and the ledger builds the two
journal lines. The caller has no generic journal grant. Currency precision, the allowed deposit
classes and ledger invariants govern writes. Reversal reads the original journal owned by the
dedicated fee path and can only invert its exact two lines.

The database reserves one fingerprint and accounting date per idempotency key and one reversal
intent per original journal. Identical retries return the same journal. Altered requests fail
closed, including changes in synthetic provenance. Rollback disables the route and retains the
intent table and unique constraints so replay evidence survives.

A reserved accounting day can close before its journal exists. A reversal has only one slot and no
other route, so its retry moves the intent forward to the open day and posts there. The move and the
journal insert lock the same intent row. A date cannot move while a journal is being inserted or after
one exists, and an attempt holding an outdated date writes nothing. The key, the fingerprint and the
original journal stay bound. A charge is never moved: billing treats the closed-day refusal as final
and re-bills under a new approved key, so a late delivery of the old key must not post a second charge.

The idempotency key accepts printable ASCII because billing cycle ids are free text. Control
characters are refused, and so is the question mark that HTTP clients substitute for characters a
header cannot carry, because that substitution could merge the keys of two cycles.

## 5. Open items / follow-ups

- ~~Read endpoints `@PermitAll`~~ — **closed (K7 / ADR-0018):** reads role-gated; declarative contract
  locked by `LedgerSecurityContractTest`.
- ~~OPA fine-grained authz advisory-only~~ — **closed (ADR-0034 Phase 5, issue #266):** sidecar deployed,
  `AUTHZ_ENFORCE=true`, `ledger_rest_ext.rego` adds the write-side operator grant
  (`operator-ledger-write`: create/reverse/trigger) plus narrow per-verified-caller M2M grants
  (`service-ledger-post` for transaction/lending/settlement-service's `postJournal`;
  `service-ledger-reverse` for transaction-service's `reverseJournal` only — lending and settlement
  have no reverse call on their clients and are NOT granted it). Gated on
  `principal.id == "service-account-openbank-services"` (identity, not the unreachable
  `principal.type == "SERVICE"` — PR #403 / `rules.yaml: authz_policy`; verified against the
  realm's Keycloak client definitions, which assign that client's service-account user NO
  realm roles). `ledger.approve` (year-close attest) and `ledger.trigger` (FX revaluation ops
  re-run) have no M2M grant at all — no in-repo caller invokes either.
  **Correction (#3765):** "no M2M grant" did not mean "not reachable by an M2M caller", and for
  `ledger.approve` it was measurably false — the role-only `operator-year-close-attest` rule
  admitted the shared and edge service-accounts, which carry `ROLE_OPERATOR` and are classified
  `HUMAN`. That rule now excludes `service-account-*`. `ledger.trigger` and `ledger.replay` are
  **still reachable** by any caller holding a `ROLE_OPERATOR` token, by TWO independent paths —
  `operator-ledger-write` and base `rest.rego`'s `matrix-allows`, since `rules.yaml:
  authz.role_action_matrix` grants both to `ROLE_OPERATOR`. Excluding service-accounts from
  `operator-ledger-write` alone would close neither, because `matrix-allows` lives in base
  `rest.rego` and no per-service extension can veto it. Tracked as the fleet decision on #3765,
  not fixable here. Residual: OPA cannot
  name WHICH of the four services sharing the `openbank-services` client is calling
  (fleet-wide principal-model limitation, not ledger-specific) — see PR body "Residual risk"
  for the accepted scope. Four-eyes
  (`four_eyes_required`) for `ledger.post`/`ledger.reverse`-shaped actions is tracked separately
  (issue #395 / PR #396 — the flag's wiring into `allow.attributes`, not this PR's scope).
- ~~Outbox dispatch fails on every tick (`HR000068`)~~ — **closed (ADR-0050 N1):** dispatch returns
  `Uni<Void>` and runs on the event loop; deterministic key + carried `event.id` (N2/N3); bounded `DEAD` (N5).
  Remaining: `FOR UPDATE SKIP LOCKED` single-writer claim for multi-writer topologies (N4 refinement); full
  `headers` JSONB CloudEvents envelope (ADR-0003).
- **Dedicated OIDC credential for ledger (S2):** ledger currently reuses the shared `account-service`
  Vault key / single `openbank-services` Keycloak client. Provision a per-service Vault path and a
  dedicated confidential client so a single key compromise no longer spans the money path. Sandbox
  risk-accepted; **prod go-live blocked on this or an explicit second-approver sign-off of S2.**
- Wire signed audit / evidence bundle (ADR-0029 D2) for non-repudiation of postings.
- ~~Mutation testing (pitest) on `validateBalance` / reversal math~~ — **verified (ADR-0030 D3,
  2026-07):** ran a real, tightly-scoped `:openbank-ledger-service:pitest` locally (188 mutations
  generated across the whole `com.openbank.ledger.domain.*` target, 124 killed = 66%, matching the
  fleet-run baseline in `rules.yaml`). Inspected `mutations.xml` specifically for `JournalEntry`
  (41 mutations, 34 killed = 83%) and confirmed **every mutant inside `reverse()` itself is
  KILLED** (conditional-negation on the `POSTED` guard and the DEBIT/CREDIT side-flip, 3/3) —
  reversal math was never the gap. The 7 `JournalEntry` survivors are either Kotlin-compiler
  `Intrinsics.checkNotNull*` scaffolding in `bookedDeltas`/`validateBalance` (not real behavior;
  standard pitest+Kotlin noise) or `getVersion` always-returns-0 (closed below). Closed the
  reversal-*adjacent* gaps a mutation-style review of `LedgerService.reverseJournal` and
  `PanacheJournalRepository.saveReversal` surfaced, none of which pitest's domain-only scope could
  have caught (both classes sit outside `targetClasses = com.openbank.ledger.domain.*`): the
  application layer's `entryNumber`/`createdAt` stamping onto the persisted reversal was previously
  asserted only indirectly; the `JournalReversedEvent` outbox payload's `originalJournalId`/`reason`
  fields were never decoded and checked; `reverse()`'s `entryDate`/`valueDate` inheritance and
  `reversalOf` FK had no dedicated assertion; `JournalEntry.version`'s round-trip was only ever
  checked at its default `0L` (indistinguishable from the surviving always-0 mutant); and the
  sequential (non-race) double-reversal path — `saveReversal`'s conditional
  `UPDATE ... WHERE status = 'POSTED'` guard plus the V12 unique-index backstop — had only a
  concurrent-race regression test (`LedgerConcurrencyIT`), not a deterministic repeat-call one. All
  now covered: `JournalEntryTest`, `JournalEntryPropertyTest`, `LedgerServiceTest`, `LedgerApiIT`.
- **Historical reversal-line corruption, generic repair (#527, 2026-07-11):** the V10-era bug
  (`reverse()` left `journalId` pointing at the original entry, so reversal lines attached to the
  wrong aggregate — the reversal persisted with zero lines, unreadable on hydration) had its code
  fix land later than the V10 data patch (V10 was a one-time hardcoded-id repair; the code fix
  landed with #528). Any reversal booked in that window re-created the same corruption with new,
  unknown ids. V13 is a generic repair, safe-by-construction: it identifies the misattached lines
  via their UUIDv7-embedded creation timestamp (ADR-0106) rather than value matching, and only acts
  when the split is unambiguous (exactly one broken reversal per original, an even line count, the
  candidate orphan half internally balanced) — anything else is left untouched with a NOTICE for
  manual review rather than guessed at. Tested against synthetic corruption + clean/correctly-
  reversed control entries in an isolated local Postgres before this PR (not run against any live
  ledger DB directly — Flyway applies it automatically on ledger-service's next normal deploy, the
  same mechanism V10/V11/V12 already used).
- Phase C: emit `AccountBookedChangedEvent` from ledger as the projection trigger (ADR-0039).

## 6. Tie-out endpoint (`GET /api/v1/control-accounts/{id}/tie-out`)

Added in Phase B to make the scheduler's daily invariant queryable by auditors and ops.

| # | Threat | Control |
|---|--------|---------|
| T5 | **Information disclosure** — tie-out response contains per-currency GL aggregates | Endpoint requires `SERVICE`, `AUDITOR`, `OPERATOR`, or `ADMIN` role (no `VIEWER`, no unauthenticated). Role enforcement locked by `LedgerSecurityContractTest`. |
| T6 | **Enumeration** — caller probes UUIDs for non-existent control accounts | Empty list returned for unknown `controlAccountId`; no 404 distinguishable from zero-activity account — timing-safe. |
| T7 | **Denial of service via large `asOf` range** — `asOf` is a single date; the query is bounded to `entry_date <= :asOf` over a single control account | Query always scans a single account; index on `(account_id, entry_date)` (V7 migration) keeps cost proportional to account volume, not total ledger size. |
| T8 | **TieOutScheduler silent failure** — exception in one currency skips remaining currencies | Per-currency `try/catch` logs `ERROR` and continues; `openbank.subledger.tieout.break` is a counter (non-zero = alert), not suppressed by exceptions. |

## 7. Four-eyes approval (ADR-0155) — STRIDE supplement

`POST /{journalId}/reverse` (`ledger.reverse`) is a money-path action OPA (`rest.rego`) can flag
`four_eyes_required`. New endpoint `PATCH /api/v1/journals/approvals/{id}` lets a DIFFERENT
operator decide the resulting `PendingApproval`; the maker retries `POST /{journalId}/reverse`
with an `X-Approval-Id` header. **`authz.four-eyes.enforce` stays `false` in this PR** — the
`ApprovalStore`/endpoint are wired (rollout tracked in issue #413, mirroring the sepa-payment
pilot), but blocking is a deliberate follow-up flip, not bundled here (see ADR-0155).

This is a NEW Redis dependency for ledger-service — previously ledger had no Redis surface at all
(see §1/namespace note, now superseded). The `ApprovalStore` (`RedisApprovalStore`) is the only
consumer; no Idempotency-Key dedup is added by this change.

Note: ledger already has an independent, in-service four-eyes control on year-close attestation
(`ledger.approve`, §4 Key invariants above — the attestor must differ from the draft author,
enforced fail-closed in both the use case and the domain). The ADR-0155 mechanism here is a
second, separate control specifically on **journal reversal** — a different action, gated through
the shared `ApprovalStore`/`AuthorizeInterceptor` path (currently advisory, `enforce=false`).

| STRIDE | Threat | Mitigation |
|---|---|---|
| **S**poofing | A caller other than an operator decides an approval | `@RolesAllowed(Roles.OPERATOR, Roles.ADMIN)` + OPA `@Authorize(action="ledger.approval.decide")` on the decide endpoint |
| **E**oP | The maker approves their own reversal request (self-approval defeats maker-checker) | `ApprovalStore.decide` throws `SelfApprovalNotAllowedException` (mapped to 403) when `decidedBy == makerId` — enforced in the domain port itself, not just the REST layer, and `makerId`/`decidedBy` both resolve via the same `.principal.name` extraction (interceptor vs. `SecurityIdentity`) so the comparison can't silently mismatch for the same real person |
| **T**ampering | A stale, mismatched, or already-consumed `X-Approval-Id` is replayed to unlock a different reversal | `AuthorizeInterceptor` requires the approval's `action` + `resourceId` + `makerId` to match the CURRENT request exactly, `status == APPROVED`, and marks it `EXECUTED` (one-time use) on success; any mismatch re-issues a fresh pending approval instead of proceeding |
| **R**epudiation | No record of who approved a gated reversal | `PendingApproval.decidedBy` + `decidedAt` recorded in the approval record itself (Redis, TTL-bounded — see Residual risk below: not yet a permanent audit trail) |
| **I**nfo disclosure | Approval id enumeration reveals journal/action metadata to an unauthorized caller | `find`/`decide` require the caller to already hold a valid, role-gated session; the id itself is a random id (`RedisApprovalStore`, not sequential) |
| **D**oS | Flooding `POST /{journalId}/reverse` to exhaust Redis with pending approvals | Bounded by the same rate-limit/idempotency controls as the gated endpoint itself; each `PendingApproval` is TTL-bounded (86400s) so abandoned records expire |
| **I**nfo disclosure | (issue #5679) `GET /api/v1/journals/approvals` lists every pending four-eyes request with its `makerId` and age | Role-gated `Roles.OPERATOR`/`Roles.ADMIN` + `@Authorize(action = "ledger.approval.read")`; the payload carries approval metadata only — the action name, the resource id and who asked — never journal line content or account balances, which stay behind the existing read-role gate (I1 above). Limit clamped to 200 — an unbounded query parameter over a Redis scan is a trivially reachable amplification. Deliberately NOT filtered to exclude the caller's own requests: hiding a maker's request from them would not stop them attempting it (the guard is in `RedisApprovalStore.decide`, server-side) and would only make the queue lie about its own depth |

**DFD update:** adds `Operator (checker) → GET /api/v1/journals/approvals → Redis (approval:*)`
and `Operator (checker) → PATCH /api/v1/journals/approvals/{id} → Redis (approval:*)` alongside
the existing `POST /{journalId}/reverse` edge; the maker's retry reuses the existing DFD edge.
**Risk class:** integrity (segregation of duties, reversal) + confidentiality (approval record scope).
**Rollback:** `authz.four-eyes.enforce=false` (default) — the endpoint and store exist but do not
change any existing request's outcome until explicitly flipped.

**Residual risk:** four-eyes `PendingApproval` records are TTL-bounded (Redis), not a permanent
audit trail (ADR-0155) — a durable-audit requirement for "who approved what, forever" would need
an additional store; not implemented in this PR. Also open (unchanged by this PR): S1 above (the
`openbank-services` shared-credential blast radius) and E1 (RBAC + OPA both key off the same role
set) apply equally to the new `ledger.approval.decide` action.

## 8. Change log

- **2026-12-01** — **Journal read exposes its authenticated origin (ADR-0392, #17821).** `GET /api/v1/journals/{journalId}` (and the other `JournalEntryResponse` reads) now return `origin {kind, submitter}` when stored. No new endpoint, role, OPA action or write path. STRIDE: *Spoofing* is the point — `submitter` is the principal the ledger itself stamped from the caller identity at posting time (V36 `origin_submitter`), never a wire value, so transaction-service can refuse to record a journal another producer posted. *Information disclosure*: the submitter is a service-account name, already readable by every `ledger.read` holder in audit trails; no customer data. Omitted when absent (`NON_NULL`), so no consumer contract changes.
- **2026-11-11** — **Storage-enforced journal invariants (ADR-0372, #15718).** Migration V44 adds
  the second check for T1 and T3 inside PostgreSQL; no endpoint, role, event or OPA action changes.
  STRIDE: *Tampering* — a writer that never loads the domain model (a migration, a repair script, a
  new repository method, a manual session) can no longer commit an unbalanced posted journal, nor
  update, delete or truncate posted journal rows and lines. Measured before writing the trigger:
  the service issues exactly one update against the two tables (`saveReversal`: `POSTED →
  REVERSED`, `version + 1`) and no delete, and inserts journals already `POSTED`, so that single
  transition is the whole allow-list. Proven by effect over plain JDBC with the domain model
  bypassed in `LedgerStorageInvariantIT`, which was run red against the schema without V44 first;
  rows T1 and T3 will cite it once it has a green result on `main`. *Repudiation* — a rewrite that is genuinely needed is
  declared per transaction with `ledger_declare_repair(reason)` and leaves one row per rewritten
  journal row or line in `ledger_repair_audit` (reason, operation, row identity, changed column
  names, database role, transaction id — never row contents); that table refuses UPDATE, DELETE
  and TRUNCATE unconditionally. The declaration is bound to the declaring transaction id, so a
  session-level setting left on a pooled connection opens nothing. *Denial of service* — every
  line insert reads its journal's state and every written journal row and line raises one deferred
  event at commit. The check is linear in journals and quadratic in the lines of one journal, and
  that region is closed by size: a posted journal may hold at most `ledger_max_journal_lines()`
  lines (500, defined in that one function) unless a repair is declared, so the worst case is a
  bounded fraction of a second. The widest journal the service itself builds is the year-end
  allocation, one line per CZK income or expense account plus retained earnings: 22 lines on the
  current chart. The posting API does not state the cap yet, because adding `maxItems` is a
  breaking change to the published contract; a wider posting is refused at COMMIT.
  **Stated limits:** the control guards against mistakes and unreviewed code, not against a
  database superuser or the table owner, who can disable or drop a trigger; it does not see
  partition `DETACH`/`DROP` or a `TRUNCATE` aimed at a single partition; and the
  runtime role can itself declare a repair, because Flyway and the service share credentials — the
  declaration is logged but not independently approved. Journals that were already unbalanced
  before V44 are reported by the migration as a warning and neither rewritten nor re-checked until
  something writes to them. Follow-ups: the CI gate `ledger-journal-rewrite-declared` (a ledger
  migration that updates or deletes journal rows must declare the repair in the same file) and the
  INSERT-only runtime role, both outside this change.
- **2026-11-10** — **Year-end result allocation (ADR-0096 D3, first half).** New surface
  `GET|POST /api/v1/ledger/close/{fiscalYear}/result-allocation`. The POST posts one closing journal
  dated 31 December that zeroes the year's CZK income/expense accounts into Retained Earnings
  (6020). STRIDE: *Tampering/Elevation* — the POST is `ROLE_OPERATOR` + `ledger.close.draft`
  (human-only maker action, no new OPA grant); a machine identity cannot reach it. The closing
  journal goes through the ordinary posting path, so the day, period and fiscal-year locks apply,
  and the attestation (four-eyes, fresh-hash re-verify) is the checker step that reviews it; an
  ATTESTED year refuses allocation (409). *Spoofing/four-eyes* — the closing journal is posted by
  the system poster, so its description is NOT the control. Every allocation is an insert-only row
  in `ledger_year_close_allocation` (V42) keyed by the journal's idempotency key; a year allocated by
  two principals keeps both, and attestation refuses ALL of them as well as the drafter.
  *Atomicity* — the whole allocation is ONE database transaction: `SELECT … FOR UPDATE` on the DRAFT
  `ledger_year_close` row, the plan, the journal posted through the ordinary posting path (its
  repository calls join the open transaction), and the attribution insert, committed together or
  not at all. There is no intermediate state and no recovery step. The `year-end-result:` key
  prefix is reserved: `POST /api/v1/journals` refuses it (400), so no other path can create a
  closing journal without an attribution. *TOCTOU* — attestation runs entirely under the same
  `SELECT … FOR UPDATE` on the year-close row, and every check (fresh trial-balance hash,
  allocators, unattributed journals) is read AFTER the lock. A conditional UPDATE alone was measured
  insufficient: under READ COMMITTED Postgres re-checks only the locked row's own columns after the
  wait, not `NOT EXISTS` subqueries, and the race IT saw allocate and attest both succeed until the
  lock moved first. The conditional UPDATE stays as a second line. *Integrity* — carry-relative: the plan comes from the year's own
  trial balance and the journal lands inside that year; the key
  `year-end-result:{year}:{plan digest}:{n}` takes the first ordinal with no journal, a replayed
  key is a 409 and never "posted", and after posting the plan must be empty (else the transaction
  rolls back). Proven on Postgres by `YearEndResultAllocationIT` and
  `YearEndResultAllocationConcurrencyIT`: a sabotaged attribution insert rolls the journal back,
  the reserved prefix is refused, racing allocations book one journal, an allocate/attest race
  never yields an attest by the allocator, and racing attests flip once.
  *Information disclosure* — the preview is a read with the same roles as the trial balance.
  Residual: a non-CZK income/expense balance is refused rather than translated; the opening-balance
  roll and an attest-time "P&L must be zero" gate are not built. Rollback: revert; already-posted closing
  journals are corrected by reversal, like any journal.

- **2026-10-28** — **Journal-approval OPA grants restored (#12906).** `ledger.approval.read` and
  `ledger.approval.decide` now admit only HUMAN operators/admins whose principal is not a service
  account. An explicit machine prohibition also overrides the base operator-read rule, so a
  client-credentials identity carrying `ROLE_OPERATOR` can neither read checker queues nor decide
  approvals. This repairs the deny-by-default outage without weakening the four-eyes boundary;
  maker≠checker remains enforced by `ApprovalStore.decide`. Rego tests cover operator grants,
  wrong-role denial and service-account denial for both actions. Rollback: revert the extension
  and regenerate the bundle; approval endpoints return to deny-by-default.

- **2026-10-17** — **Day-close participants (ADR-0342, #13167).** New inbound surface
  `/api/v1/ledger/accounting-days/{date}/participants`: `PUT …/{participant}` (product service
  reports RAN / SKIPPED / REFUSED for a day), `PUT …/{participant}/waiver` (operator), `GET` (read
  roles). New table `ledger_close_participation` (V33, append-only history). `AccountingDayScheduler`
  now also requires every declared participant to have reported before `CUTOFF → TIED_OUT`
  (`openbank.ledger.close.participants-mode`, ships `shadow`). **STRIDE-S/E:** the PUT is admitted
  under the existing `ledger.create` grant (no rego change), so any principal that may post journals
  reaches it; the use case then requires the caller's VERIFIED service-account
  (`ServiceAccountIdentity.verifiedPrincipalName`: `azp` bound to `preferred_username`) to equal the
  principal declared for that participant — a different service-account, or a human token, is 403.
  A participant cannot write `WAIVED`; waiving is `ROLE_OPERATOR` + `ledger.approve` and records the
  operator's `sub`. **STRIDE-T/R:** reports are append-only rows with reporter and time; a report into
  a `TIED_OUT`/`LOCKED` day is stored with `late=true` and never moves the day, so a late or replayed
  report cannot reopen or rewrite a closed day. **STRIDE-D:** a participant that never reports holds
  the day in CUTOFF under `enforce`, which the existing stuck-CUTOFF alert pages and the waiver
  releases; in `shadow` (shipped default) nothing is held. **Information disclosure:** rows carry
  counts, service names and bounded automatic failure categories. Operator identities and free-text waiver reasons are intentional audit personal data, not anonymous counts. The closed-day 409 body now also carries
  `code: ACCOUNTING_DAY_CLOSED` (no new data). Rollback: revert the application while preserving additive V33 audit history; schema removal needs a separate reviewed retention/rollback plan.
- **2026-10-19** — **Treasury instrument accounts, `V35` (ADR-0344 D7).** Also maps the matrix's accounting classes onto them in `accounting_class_gl_map` (78 rows, seeded by code as V32 does, with a count and currency check that fail the migration) and adds nine instrument roles to the closed role vocabulary (CHECK + `AccountingRole`, additive). 66 new leaf GL accounts (33 per
  currency, EUR = CZK code + 1) for the treasury posting-rule matrix: securities by IFRS 9 category and
  their premium/discount, accrued interest per product family, treasury loans, repo payable and reverse
  repo receivable, derivative assets and liabilities at fair value, the FVOCI reserve (EQUITY), realised
  and unrealised P&L, and memo pairs (an asset and a contra liability) for forward commitments and repo
  collateral — the chart has no off-balance type, so a memo journal balances within its pair. Additive
  only; fixed ids by the V29 convention; no API, role or policy change. **STRIDE-T:** posting still goes
  only through `POST /api/v1/journals`, balanced per currency, and a line in the wrong currency is 422;
  `TreasuryInstrumentAccountsPostingIT` posts to every new account in its currency and proves the wrong
  currency is refused (and fails, naming the account, when a row is removed from the migration).
  **Residual:** memo accounts appear in the trial balance as asset/liability pairs that always net to
  zero; reporting that must exclude them filters codes 9xxx. Rollback: delete the rows while no
  journal line references them.

- **2026-10-17** — **The pension company's co-instance (`ledger-pension-co`) gets its own outbound
  identity (PR #13127).** Previously the deployment projected account-service's `OIDC_CLIENT_SECRET`,
  so its outbound calls authenticated as another service's client. It now authenticates as its own
  Keycloak client `openbank-ledger-pension-co`, whose secret lives under its own Vault key
  `keycloak/ledger-pension-co` and which holds NO realm role; `QUARKUS_OIDC_CLIENT_CLIENT_ID` selects
  it. **STRIDE-S/E:** the credential is no longer reusable across services (a leak of it impersonates
  only this co-instance, and a leak of account-service's secret no longer reaches the pension books),
  and the client carries no privilege to widen. No inbound endpoint, port or NetworkPolicy changes.
  **Residual risk (behaviour change):** the operator-triggered FX revaluation call from the
  co-instance to fx-service now arrives as a principal fx-service names in no rule, so it is DENIED
  there. The co-instance therefore cannot run FX revaluation until a named fx-service rule exists;
  none is added here, and one should be added only if the pension books ever need revaluation (fail
  closed is the intended default). Rollback: revert the commit and the realm/ExternalSecret change
  together.

- **2026-10-03** — **SENT outbox rows are purged after 7 days** (ADR-0329, ADR-0327 D8). `ledger_outbox` kept every SENT row, payload included, indefinitely: `purgeSent` existed and nothing called it. The shared libs-runtime `OutboxSentRetentionJob` now deletes SENT rows whose `sent_at` is older than `openbank.outbox.retention.sent-days` (default 7) nightly in bounded batches; its v1 repository opts in by delegating `SentOutboxRetention` to `PanacheOutboxRetention`. PENDING, FAILED, DISPATCHING and DEAD rows are never touched. Information disclosure: shrinks the window in which a database read (replica, backup, operator query) exposes past event payloads. No new endpoint, caller or privilege; replaying an event older than 7 days now comes from the broker or audit-service, not this table.

- **2026-09-26** — **AuthzProducer replaced by the shared libs-runtime OPA PDP producer** (PR
  #10952). The former service-local producer was removed; its replacement is
  `OpaPolicyDecisionPointProducer` in libs-runtime;
  `application.yaml` now sets `openbank.authz.opa-pdp-producer.enabled: true` to opt into
  `OpaPolicyDecisionPointProducer` (openbank-libs-runtime), gated by that build
  property (`enableIfMissing = false`), so the wiring stays off for any service that does not set
  it. The producer is NOT `@DefaultBean`: if this service's own `src/main` ever produces a second
  `PolicyDecisionPoint` bean, `quarkusBuild` fails loudly on an ambiguous CDI dependency instead of
  one silently displacing the other. Same `opa.url`/`opa.path`/`opa.timeout-ms` defaults as the deleted producer
  (`http://localhost:8181`, `/v1/data/openbank/rest/allow`, 500 ms) and the same fail-closed
  behaviour on OPA sidecar failure — `OpaSidecarPolicyDecisionPoint` itself is unchanged, only its
  construction site moved from a per-service copy to the shared producer. No new caller, endpoint,
  network edge or privilege; no new trust boundary.

- **2026-09-21** — **First per-service M2M identity on the ledger write path (#10486 step 1).**
  interest-service's capitalization journal now arrives as its own Keycloak client
  `openbank-interest` (principal `service-account-openbank-interest`, realm role `ROLE_API` only)
  instead of the shared `openbank-services` principal. Two changes here, both on
  `POST /api/v1/journals` only: `postJournal`'s RBAC widens from `ROLE_OPERATOR` to
  `ROLE_API, ROLE_OPERATOR` (RBAC runs before OPA, so no rego rule could admit a ROLE_API-only
  caller otherwise), and `ledger_rest_ext.rego` gains `service-interest-ledger-post`, gated on
  `input.principal.id` and on `ledger.create` alone. **STRIDE-E:** the RBAC widening is the new
  exposure — every ROLE_API holder now reaches OPA for `ledger.create`. OPA is therefore the whole
  control for them, and it is identity-gated: measured with `opa eval` on the regenerated
  `ledger-opa-bundle`, another ROLE_API service account (`service-account-openbank-mcp-service`)
  and a no-role principal are DENIED `ledger.create`, the new identity is DENIED
  `ledger.reverse`/`ledger.approve`, and every existing principal's decision is byte-identical to
  `main`'s bundle (shared client, edge, staff operator). The shared client's `ledger.create` path
  (`service-ledger-post`) is untouched; with this RBAC change it no longer depends on the shared
  account holding `ROLE_OPERATOR`, which is the precondition for #10486's final step (dropping that
  role). `reverseJournal` stays `ROLE_OPERATOR`-only. Rollback: revert the commit — the interest
  client falls back to nothing (its post 403s), so revert the interest-service change with it.

- **2026-09-07** — Idempotency contract of the close-cycle POSTs verified and documented
  (ADR-0294, burn-down #8351). No code change: open-day and transition already conflict loudly
  on replay (natural key in path + `uq_accounting_day_business_date`, V21), year-close and
  period-close drafts already refresh idempotently while DRAFT and conflict once
  ATTESTED/FROZEN (`uq_year_close_fiscal_year` V9, `uq_closed_period` V22). Spec-only: the
  OpenAPI descriptions now name the ADR; the four baseline entries re-point to it. No new
  endpoint, caller, privilege or control bypass.
- **2026-09-01** — `POST /api/v1/journals` answered **500** rather than 400 for two shapes of
  malformed input: a `null` element inside the `lines` array, and an absent request body. Neither
  crossed a trust boundary, moved money or bypassed a control — `@RolesAllowed(OPERATOR)`, the
  `@Authorize(action = "ledger.create")` OPA gate and `validateBalance()` all run unchanged, and
  the request failed before reaching the domain in both cases. It is recorded here because the
  inbound REST surface changed shape: `PostJournalRequest.lines` is now `List<PostJournalLineRequest?>`
  and the body parameter is nullable, so the `requireNotNull` guards are reachable instead of dead
  code (Jackson's Kotlin module null-checks constructor parameters, never collection elements; and
  a `suspend fun` emits no `Intrinsics.checkNotNullParameter`, so the injected null flowed into the
  body and died at the first dereference). **STRIDE-D:** the 5xx was the availability-signal defect
  — a caller could not distinguish "I sent a bad request" from "the server is broken", which on a
  money path decides whether it retries, and it burned SLO error budget on client error. Both now
  raise `IllegalArgumentException`, mapped to 400 by libs-runtime's `CommonExceptionMappers`; no
  service-local mapper is added (#526). No new caller, endpoint, role, network edge or privilege.
  Rollback: revert the two declarations to their non-nullable form, restoring the 500.
  Refs #5913.

- **2026-08-26** — `POST /api/v1/journals` now copies the trusted synthetic classification from
  `SyntheticTaintRequestFilter` into the `JournalPosted` and derived `AccountBookedChanged` outbox
  rows for that posting. The REST resource reads only the server-side request property after the
  filter authenticates a configured canary principal; it does not trust a request header, JWT
  claim, coroutine MDC value or unconfigured caller. **STRIDE-S/T:** a normal caller cannot label
  a real ledger event synthetic, because the default is false and only the filter's fail-closed
  decision is copied. No principal is configured and no regulatory consumer is changed here; this
  neither activates a money-moving synthetic journey nor claims FINREP/COREP/AML exclusion.
  Rollback: revert propagation, restoring false on newly written rows.

- **2026-08-24** — Synthetic-journey taint now reaches this service over its existing internal FX REST edge through `SyntheticTaintClientFilter` (ADR-0252, #4348). This adds no caller, endpoint, network-policy edge, privilege or ledger-control bypass. It is the prerequisite for correctly classifying synthetic postings at a later persistence-backed ledger boundary; a fleet gate requires every new client to choose propagation or a reasoned external boundary.
- **2026-08-22** — `POST /api/v1/journals` answered 500, not 400, for a body carrying a `null`
  element in `lines` (issue #5913): `List<PostJournalLineRequest>` is a compile-time-only non-null
  promise Jackson does not keep at runtime, so `request.lines.map { it.toCommand() }` threw NPE on
  the first null element — the same shape CLAUDE.md records for a non-null `@QueryParam`, where the
  declared type only decides **where** the failure lands, never whether one happens. Fix: the
  element type becomes nullable and each element is checked with `requireNotNull` carrying its
  index; libs-runtime maps `IllegalArgumentException` to 400 (no service-local mapper, #526). `400`
  added to the OpenAPI spec's documented responses for this operation (`info.version` 1.16.0 ->
  1.17.0). **No new trust boundary, caller, or field** — same endpoint, same shape, an
  input-validation fix. Rollback: revert; the previous behaviour was a 500 on malformed input.
- **2026-08-19** — `ApprovalResource` served only `PATCH /{id}` (decide), so a `ledger.reverse`
  four-eyes decision parked at 202 was discoverable only by whoever had been handed its approval
  id out of band — the ceremony completed only if the two operators were already talking, and the
  24h Redis TTL then expired the request silently otherwise (issue #5679, mirroring sanctions
  #3472). Added `GET /api/v1/journals/approvals` (§7 new I row); no new trust boundary crossed —
  same `RedisApprovalStore`, same role gate shape as the existing decide endpoint, additive-only
  OpenAPI change (1.15.0 -> 1.16.0, ADR-0048).
- **2026-08-16** — Outbound OIDC client was never configured (#3921, follow-up to the 2026-08-09
  entry below). That entry's "Same … OIDC client-credentials posture" line described a posture
  that did not exist: `application.yaml` declared `quarkus.oidc` (inbound, validates tokens
  arriving here) and no `quarkus.oidc-client` (outbound, mints the token `FxServiceClient`'s
  `OidcClientRequestReactiveFilter` attaches). The two blocks share three field names and differ
  by one hyphen, so the gap read as configured on inspection. Effect: every `FxServiceClient` call
  left with no `Authorization` header at all — a 401 from fx-service, not a 403 — and the daily FX
  revaluation had failed on **every run it ever made**
  (`openbank_workflow_success_recorded{workflow="ledger-fx-revaluation"} = 0`; caught only by
  `FxFixingAgeAbsent`, an `absent()` alert on a gauge the run never got far enough to register).
  Fixed by adding `quarkus.oidc-client` with `auth-server-url:
  ${QUARKUS_OIDC_AUTH_SERVER_URL:http://localhost:8080/realms/openbank}` — the same variable the
  inbound `quarkus.oidc` block already reads, and which the deployed workload already sets, so no
  gitops change was needed. **No new trust boundary**: the edge, host, route, authz posture and
  Vault-projected `OIDC_CLIENT_SECRET` (S2 above) are unchanged — this restores the M2M identity
  the edge was always meant to present, rather than adding a capability. Enforced fleet-wide by
  `check-oidc-client-configured.py` (six services fixed; ledger and settlement money-path).
- **2026-08-09** — Outbound client edge + posting semantics (#3921, correctness half). Two changes to
  the money path, and the second is the one that needs the scrutiny.
  **(a) Outbound edge.** `FxServiceClient.getRate` now sends `asOf=<business day>` alongside
  `source=CNB`. Same host, route, method, authz and OIDC client-credentials posture — one query
  parameter, no new dependency and no new trust boundary. It removes a *correctness* exposure
  rather than adding one: a belated or manual revaluation of an older day used to be marked at
  **today's** fixing, because the port had no date to ask with. A day with no fixing in effect now
  answers 404, which the adapter maps to `null` exactly as it already did for an un-ingested
  currency, so the leg skips loudly (`FxRevaluationSkippedAllLegs`) instead of marking at a wrong
  rate.
  **(b) A corrected fixing can now post.** `fx-reval-{date}` keyed the entry on the business day
  alone, so `postJournal`'s idempotency short-circuit returned the ORIGINAL entry on any re-run —
  a corrected ČNB fixing could never be incorporated, and the run reported `posted = true` having
  changed nothing. The key now carries a 12-hex-char SHA-256 digest of the fixing set the posting
  was built from, so a different fixing is a different key.
  **Why this does not double-count, which is the whole risk.** `FxRevaluationPosting.movement` is
  carry-relative — `round(position × rate) − carryCzk`, where `carryCzk` is the counter-value
  account's trial-balance net — and the trial balance is cumulative to the business day
  (`entry_date <= :asOf`). The first posting carries `entryDate = command.date`, so a correcting
  run reads its own predecessor and posts only the DIFFERENCE. Invariant §4 ("the position after
  n postings equals the latest mark") is preserved by construction, not by convention, and
  `a corrected fixing posts a superseding entry for the difference, under a different key` asserts
  it arithmetically (25,145,000 + 355,000 = 25,500,000).
  **Rejected alternatives**, on failure mode rather than taste: *reversal-and-repost* uses the
  available `reverseJournal` to produce three entries whose net is identical, and adds a failure
  mode the superseding form lacks — a reversal that commits without its repost leaves the position
  marked at nothing, whereas an interrupted superseding run leaves it merely stale. *Overwriting
  the original entry* is unavailable and correctly so: entries are append-only and an attested
  year refuses new activity (`requireOpenPeriod`), so a correction into a closed period fails
  loudly as a posting into a locked day, governed by the existing day/period locks — those are
  unchanged and still apply to the correcting entry.
  **Repudiation:** improved. The entry description already named the fixings (step 2); the key is
  now derived from them, so "which fixing valued this position, and which superseded it" is
  answerable from the ledger for the first time. **EoP/authn:** unchanged — the correcting entry
  is posted by the same `SYSTEM_USER` under the same day and period locks as any other
  revaluation. **Degradation:** with no `validFrom` on any leg there is no identity to key on and
  the key falls back to exactly `fx-reval-{date}`; corrections stay impossible, deliberately,
  since a fabricated identity would be worse than an honest inability, and the state is visible
  via `openbank_fx_fixing_age_seconds` and the missing `[fixings …]` suffix.
  Rollback: revert. Entries already posted under either key form remain valid and independently
  correct, because each one only ever booked a delta.

- **2026-08-05** — Prohibit the customer-edge M2M principal from every ledger write, including
  year-close attestation (#3734). `operator-ledger-write` and `operator-year-close-attest` were
  role-only, and `rules.yaml`'s `role_action_matrix` grants `ledger.create/reverse/trigger/
  replay` to `ROLE_OPERATOR`. The customer-facing edge identity
  (`service-account-openbank-edge`, HUMAN-classified, ROLE_OPERATOR) was therefore admitted to
  the **book of record's** writes — post/reverse a journal, re-run an FX revaluation — via base
  `matrix-allows`, and to `ledger.approve` via the attest rule, whose own comment has always
  said no SERVICE principal must ever reach it. This is the single most sensitive row in the
  #3734 matrix. Fleet caller audit: **no `ledgerServiceUrl` exists anywhere in customer-edge** —
  no edge ledger caller at all; the legitimate M2M writers (transaction/lending/settlement via
  the shared client) keep their identity-scoped `service-ledger-post` / `service-ledger-reverse`
  rules. Tightening is two-layered: both operator rules now exclude every `service-account-*`
  principal (also closing `ledger.trigger`/`replay` to the shared client, which the ext already
  documented as intentionally unmapped — the matrix grant is a separate pre-existing over-grant
  this PR does not touch), and an edge-scoped `prohibited` clause vetoes all five write actions
  — `approve` included despite no matrix grant, so no future matrix edit can hand the edge a
  statutory close event — at the allow head. Falsified by `ledger_rest_ext_test.rego` (stripping
  either layer turns 7 of 12 tests red); the ext moved from a generator heredoc to a standalone
  `ledger_rest_ext.rego` so `opa test` can load it. Rollback: revert the ext — no live caller is
  lost, as no edge ledger path exists.
- **2026-07-12** — Wired the four-eyes (maker-checker) enforcement *mechanism* (ADR-0155) onto
  `ledger.reverse`, mirroring the account/sepa-payment/lending rollouts (issue #413). This is
  ledger-service's first-ever Redis dependency: new in-namespace `redis` Deployment/Service
  (`openbank-infra/gitops/components/ledger/redis.yaml`) plus a `redis-ingress-allow-list`
  NetworkPolicy, `QUARKUS_REDIS_HOSTS` wired on the Rollout, and `quarkus-redis-client` added to
  the build. The Redis approval-store wiring (subsequently consolidated into libs-runtime
  `RedisApprovalStoreProducer`, which supplies `RedisApprovalStore`) and `PATCH
  /api/v1/journals/approvals/{id}` checker-decide endpoint (`@RolesAllowed(Roles.OPERATOR,
  Roles.ADMIN)`, `@Authorize(action = "ledger.approval.decide")`); two new exception mappers
  (`SelfApprovalNotAllowedMapper` → 403, `InvalidApprovalStateMapper` → 409) appended to the
  existing `ExceptionMappers.kt`. STRIDE supplement added in §7 above. **`authz.four-eyes.enforce`
  stays `false`** — no behavior change to any existing request; this PR only wires the mechanism.
  Rollback: revert the commit (no DB/schema change; `ApprovalStore` records live in Redis with a TTL).
- **2026-08-08** — **The ČNB fixing's `validFrom` now crosses the fx-service seam** (issue #3921).
  `CnbRateProvider` returned a bare `BigDecimal?`, and `FxServiceClient`'s DTO declared only
  `baseCurrency/quoteCurrency/bidRate/askRate` — fx-service was already serving `validFrom`, and
  `@JsonIgnoreProperties(ignoreUnknown = true)` silently dropped it. The port now returns
  `CnbFixing(rate, validFrom)` and `FxServiceCnbRateAdapter` carries it through. **Risk class =
  information disclosure**, and it is a bounded *decrease* in blind trust rather than an increase:
  no new endpoint, no new caller, no authorization or NetworkPolicy change, and the field was
  already on the wire — this side simply stops discarding it. It is a published reference rate, so
  it discloses nothing about any customer or position. The only new outbound artifact is a metric,
  `openbank.fx.fixing.age_seconds{currency}`, which carries a currency label and an age in seconds
  and no amount, account or party.
  **Why it matters here**: nothing anywhere compared a fixing's age to now. The service-side bound
  is date-blind (`CNB_VALIDITY_DAYS = 3`, `validTo > :now`), so a stale rate revalues silently, and
  the one alert meant to catch the silent case — `FxRevaluationSkippedAllLegs` — selected
  `{namespace="fx"}` while the log line it matches is emitted only by this service, deployed to
  namespace `ledger`. It could never fire. That selector is corrected in the same change.
  **Explicitly NOT addressed**: a late or corrected fixing still cannot be incorporated.
  `idempotencyKey = "fx-reval-{date}"` carries no rate identity, so a re-run returns the existing
  entry and reports success while every position marked that day keeps the superseded rate's CZK
  counter-value. That needs a correcting-entry decision, not a patch, and #3921 stays open for it.
  Rollback: revert; the field is read-only on this side and nothing persists it.

- **2026-08-14** — Closed-period freezes now retain their exact trial-balance lines for FINREP/COREP
  (ADR-0096 D1 expand stage). The security boundary is the evidence write: `freeze` re-computes and
  hash-compares the DRAFT, then writes the exact reverified lines, status transition and outbox row
  in one reactive transaction. **Tampering:** the new table has a database trigger rejecting update
  and delete, its FK is `ON DELETE RESTRICT`, and FROZEN reads use those rows rather than a mutable
  journal aggregate. **Repudiation:** the stable existing hash is retained and callers can reproduce
  the lines it anchored; the endpoint's DRAFT/no-record behavior remains live computation. **DoS:**
  line inserts occur only during an operator four-eyes freeze, not on the posting path. **Rollback:**
  before FINREP depends on the source, stop writers and archive frozen evidence, then remove the
  trigger/function/table; never delete attested evidence as a convenience rollback.

- **2026-08-27** — Journal posting now emits the bounded internal span
  `ledger.journal.post`, asserted against an SDK exporter while the real reactive repository writes
  a balanced journal and transactional outbox rows in `LedgerOutboxProjectionIT` (issue #7383).
  **Information disclosure:** the span has one allow-listed attribute only,
  `openbank.ledger.journal.status`; it carries no journal/account/transaction IDs, actor,
  idempotency key, amount, currency, description, or payload. **Tampering:** telemetry is
  observational and cannot alter the posting, its balance validation, day/period locks,
  idempotency, or transactional outbox. **Availability:** tracing failure is not caught or
  translated into a financial success; an application failure remains an error span and propagates
  unchanged. Rollback: revert the instrumentation and its contract test; no stored financial data,
  schema, caller, endpoint, role, or policy changes.

- **2026-09-04** — Journal entries now carry the `synthetic` taint themselves, not only the
  outbox (ADR-0252 phase 1, #8615, refs #4348). V24 put `synthetic` on `ledger_outbox`, so the
  taint survived onto Kafka but died in the book of record — regulatory returns are built from the
  journal (FINREP reads the trial balance, not the event stream), so a canary posting summed into
  the same balances as real customer money with no dimension to exclude it by. The column sits on
  `journal_entries`, not `journal_lines`: a journal is balanced within itself
  (`JournalEntry.validateBalance`), so excluding whole entries keeps debits == credits, while a
  per-line filter could split a balanced entry and unbalance every aggregate that used it.
  **New surface on `GET /trial-balance`:** a `scope` query param (`REAL_ONLY` default,
  `SYNTHETIC_ONLY`, `ALL`) selects the population; the response echoes the scope it counted.
  Risk class = **information disclosure** (an authorized reader can now select synthetic-only
  activity, which was previously invisible as a category) and **tampering** (a wrong default would
  silently include canary postings in a regulatory figure). Mitigated by the default (`REAL_ONLY`)
  matching what a regulatory reader needs without the caller having to know the dimension exists,
  and by the same `@RolesAllowed`/`@Authorize("ledger.read")` gate the endpoint already had — no
  new role or policy. Rollback: revert; `synthetic` defaults false on existing rows via the
  migration's backfill, so no read observes a changed value for pre-existing data.
- **2026-09-05** — Input validation hardened on the FX revaluation ops trigger
  (`POST /api/v1/ledger/fx-revaluation`): a malformed `date` is rejected as 400
  (`IllegalArgumentException` via libs-runtime `CommonExceptionMappers`) where a raw
  `DateTimeParseException` previously surfaced as 500; a blank date still defaults to today
  (Europe/Prague). Found by the api-fuzz lane (#8832). No new surface, role, or data flow — same
  endpoint, same authz (`ROLE_OPERATOR`), tighter input handling. The blank-date 500 the fuzzer saw
  was harness-environment-only (no fx-service in the single-service lane); loud failure on a down
  ČNB rate dependency stays by design. Risk class = **availability**. Rollback: revert the guard.

- **2026-09-13** — `JournalPosted` adds the constant `sourceService=ledger-service` to its existing
  transactional-outbox payload. The field lets a shared-topic consumer reject forged or misrouted
  bodies before projecting the journal reference as complaint evidence. It adds no journal lines,
  amount, account, actor or description and does not change ledger posting. Risk class = provenance
  integrity with low additional disclosure. Rollback is wire-compatible because the field is additive.

- **2026-09-20** — **Two new inbound edges over a new private-CA mTLS listener** (8443, client auth
  REQUIRED, TLSv1.3; server cert `ledger-service-internal-tls`), the same shape as account-service
  and party-service. HTTP/8101 is unchanged for its existing callers (transaction, lending,
  settlement, balance, billing, finrep), so this is additive, not a migration. The two callers on
  8443 are clearing-service `NetSettlementPostingConsumer` (ADR-0281, `ClearingLedgerRestClient`)
  and interest-service `RestLedgerPostingAdapter` (ADR-0033 §D, `LedgerRestClient`), both doing
  `POST /api/v1/journals` (`ledger.create`) as the shared `service-account-openbank-services` —
  which `ledger_rest_ext.rego`'s `service-ledger-post` already admits for `ledger.create` only, so
  there is no policy change and no new action. Neither caller has a `reverseJournal` method, so
  `service-ledger-reverse` is untouched. Before this, neither caller's gitops manifest set
  `LEDGER_SERVICE_URL`, so both dialled the `application.yaml` fallback `http://localhost:8101`
  inside their own pods: the edges existed in code and never reached this service, and neither
  net-settlement nor capitalization journals have ever been posted from the cluster. **Risk class:**
  the book of record gains two authenticated write callers that were always intended to have it
  (integrity of journal ingestion); no new principal, no new action, no widened role. The shared
  service-account identity means OPA still cannot distinguish which of the five M2M posters is
  calling — unchanged residual risk, already recorded against `service-ledger-post`. Rollback: drop
  the two callers' `LEDGER_SERVICE_URL` env vars and the listener env; the 8101 path is untouched
  throughout, so nothing that works today depends on this change.

- **2026-09-20** — **Correction, and the fix: the 8443 listener's client-certificate validation was
  declared but not in effect.** Earlier entries describe this listener as "client auth REQUIRED".
  That posture was expressed only as the container env `QUARKUS_HTTP_SSL_CLIENT_AUTH`, and
  `quarkus.http.ssl.client-auth` is a **build-time** property: Quarkus fixes it into the image at
  build time and ignores a differing runtime value (it says so in the boot log). The deployed
  listener therefore ran with the default, `none` — server-authenticated TLS, encrypted in transit,
  but the caller's certificate was not demanded or validated. The transport-confidentiality claims in
  the earlier entries hold; the caller-authentication half did not, and those entries should be read
  with this one. Completed here by setting `quarkus.http.ssl.client-auth: required` in this service's
  `application.yaml`, the file the image is built from, so the value is baked rather than injected;
  the gitops env is kept in the same spelling so manifest and image cannot disagree. Every declared
  caller of this listener already mounts a private-CA client certificate and names it on its
  rest-client, so no caller changes posture. **Risk class:** authentication of east-west callers —
  restored to what the design always stated. Rollback: revert the property (and expect the listener
  to return to server-only TLS).
- **2026-09-21** — **Two more per-service identities on `ledger.create` (#10486 batch 1).** `service-lending-ledger-post` (`service-account-openbank-lending`) and `service-clearing-ledger-post` (`service-account-openbank-clearing`), each gated on `input.principal.id` and on `ledger.create` alone — same shape as the interest rule. No RBAC change (postJournal already admits `ROLE_API` since step 1). Measured with `opa test`: both identities are DENIED reverse/trigger/replay/approve/close.draft, and neither rule admits the other, the interest client or the shared client; removing either `principal.id` line turns three must-deny tests red.
- **2026-09-21** — **`ledger.reverse` reachable by one per-service identity (#10486 batch 2).** `reverseJournal`'s RBAC widens from `ROLE_OPERATOR` to `ROLE_API, ROLE_OPERATOR` (RBAC runs before OPA, so no rego rule could admit a ROLE_API-only caller otherwise). Two identity rules: `service-transaction-ledger-write` (`service-account-openbank-transaction`: `ledger.create` + `ledger.reverse`) and `service-settlement-ledger-post` (`service-account-openbank-settlement`: `ledger.create` + `ledger.read`). **STRIDE-E:** every ROLE_API holder now reaches OPA for the book-of-record reversal; OPA is the whole control for them and it is identity-gated — `ledger_rest_ext_test.rego` proves another ROLE_API service account and each batch-1 poster (lending, clearing, interest) are DENIED `ledger.reverse`, each batch-2 identity is denied every action it was not granted, and neither rule admits the other or the shared client. Removing the `principal.id` line of the transaction rule turns 7 tests red, of the settlement rule 5. `AUTHZ_ENFORCE` is `"true"` for ledger-service in gitops. The shared `service-ledger-reverse` rule is untouched (removed in #10486's final step). Rollback: revert together with the callers.
- **2026-09-24** — **New read-only caller: risk-engine (ADR-0314 phase 0, #10618).** The `risk`
  namespace joins ledger's ingress allow-list (regenerated by `gen-network-policies.py` from
  risk-engine's Deployment env). It calls only `GET /api/v1/journals/trial-balance` and
  `GET /api/v1/journals/sub-ledger-balances`, over the private-CA mTLS listener on 8443 with its
  own client certificate (`risk-internal-tls`), as the shared `openbank-services` principal, which
  ledger already authorizes for `ledger.read`. No rego, RBAC or listener change here. **STRIDE-I:**
  one more reader of per-customer deposit-control balances; it writes nothing to the ledger.
  Rollback: remove the risk-engine Deployment env and regenerate the policies.
- **2026-09-25** — **New caller: treasury-service on its own identity (ADR-0315).** `service-treasury-ledger-post` (`service-account-openbank-treasury`, Keycloak client `openbank-treasury`, ROLE_API only) is gated on `input.principal.id` and on `ledger.create` alone; it posts deal settlement, maturity and reversal journals (idempotency key `treasury:<dealId>:<settled|matured|reversed>`) and reverses by posting an offsetting journal, so it holds no `ledger.reverse`, `ledger.read` or any other ledger action. The edge is the private-CA mTLS listener on 8443 (client cert `treasury-internal-tls`), and the ledger ingress allow-list gains the `treasury` namespace. **STRIDE-E:** one more money-path writer, bounded to balanced journal creation by identity. Measured with `opa test`: the identity is DENIED reverse/trigger/replay/approve/close.draft/read, and the rule admits no other ROLE_API account; replacing its `principal.id` line with a `service-account-` prefix match turns three must-deny tests red. Rollback: remove the rule and the treasury Deployment env, regenerate bundles and policies.
- **2026-09-25 — treasury chart (ADR-0315, #10618).** `V29__treasury_money_market_accounts.sql` seeds
  14 leaf accounts with fixed ids (EUR nostro 1002; MM placements 1500/1501; deposit facility at ČNB
  1510; accrued interest 1520/1521 and 2310/2311; MM borrowings 2300/2301; MM interest income
  4200/4201 and expense 5200/5201) and re-keys CZK nostro 1001 to its fixed id ONLY while nothing
  references it (journal lines, child accounts, frozen-period trial-balance lines); otherwise it
  leaves 1001 untouched and treasury's CZK postings fail with 422 rather than land elsewhere.
  **STRIDE-T:** no validation or posting path changes — the accounts are ordinary leaves under the
  same currency-match and balance checks, written only through `postJournal`.
- **2026-09-26** — **`POST /api/v1/journals` answers `Idempotent-Replayed: true|false` (#10904).**
  A replayed idempotency key got the same 201 and the same body as the original posting, so a
  caller could not tell a posting from a no-op. The lending ledger backfill proved the harm: a second
  request replayed all 352 legs, booked nothing, and still reported 44 loans as posted. The use case
  now returns whether the key was already posted, from both the sequential replay and the
  concurrent-race recovery, and the resource sets the header. Status code and body are unchanged.
  **STRIDE-I:** the header tells the caller only whether a key it supplied itself was already
  posted. It is set solely on the authenticated create path (`ROLE_API`/`ROLE_OPERATOR`, then
  per-identity rego), and answering at all already required a balanced, valid request, so it is no
  oracle over other callers' keys beyond what the unchanged replay body already returned.
  **STRIDE-R:** it strengthens non-repudiation, because a caller's audit record can now tell "posted"
  from "already posted". No validation, posting, lock or outbox path changes. Rollback: drop the header.

- **2026-09-27** — **ApprovalResource migrated onto ApprovalEndpointSupport (#10917/#11031/#11062),
  no wire change.** The maker-checker four-eyes endpoints (`GET .../approvals`,
  `PATCH .../approvals/{id}`) now delegate their body — limit clamping, the null-body-is-400
  guard (#3029), unknown-id-is-404, checker-identity resolution and the self-approval refusal — to
  the shared `ApprovalEndpointSupport` (libs-runtime). Only the `@Path`/`@RolesAllowed`/
  `@Authorize` annotations and the Quarkus resource class stay per-service. Paths, roles, status
  codes and JSON field names are unchanged; ApprovalResourceMappingTest (since replaced by the shared `ApprovalEndpointConformance` suite) covers the mapping.
  **Risk class:** none — response-plumbing de-duplication only; the self-approval check (a maker
  cannot approve their own request) is preserved verbatim in the shared implementation, and a
  maker-cannot-approve-own test exists for this service. Rollback: revert to the inline
  implementation this PR replaces.

- **2026-09-27** — **Read-only balance in an account's own currency (#11107).**
  `GET /api/v1/journals/accounts/{code}/balance?asOf=&currency=` sums the native `amount` of booked
  lines on one GL account in one transaction currency (every other aggregate here sums the CZK
  `base_amount`), so a foreign-currency nostro such as 1002 EUR has a balance in EUR. It is gated
  exactly like the trial balance (`@RolesAllowed` read roles, OPA `ledger.read`); no new action, no
  rego change, no write, lock or outbox path. **STRIDE-T (misstatement):** only lines whose own
  currency equals `currency` contribute, which also excludes the FX revaluation's base-only CZK legs;
  `scope` defaults to `REAL_ONLY` as on the trial balance. `AccountCurrencyBalanceIT` asserts the exact
  sum against real Postgres with a base-only line, a later line, a PENDING line and another account's
  lines present; dropping the currency predicate turns 3 of its 4 tests red. **STRIDE-I:** it reveals
  one account's total that the trial balance already reveals to the same callers, in a different
  unit. Required `asOf`/`currency` are nullable + `requireNotNull` (400), an unknown code is 404.
  Rollback: remove the endpoint.

- **2026-09-28** — **`ApprovalEndpointSupport.decide()` now resolves the checker identity lazily,
  after the null-body check (#11047/#11061).** The prior parameter was a bare `SecurityIdentity`,
  which looked like it deferred `checkerId()` resolution past `requireNotNull(request)` but did
  not: Kotlin evaluates a call's argument expressions before the function body runs, so passing a
  caller's `lateinit var identity` as that argument threw UninitializedPropertyAccessException at
  the call site whenever the body was null — before `decide()` ever reached its own null-body
  guard, inverting the documented and tested "null body rejected before any identity is resolved"
  contract (`ApprovalNullBodyTest`, #3029). `decide()` now takes an
  `identityProvider: () -> SecurityIdentity` supplier; this service's call site is migrated to
  `support.decide(id, request) { identity }`, and the supplier is invoked only after
  `requireNotNull(request)` returns. **Risk class:** none — fixes an incorrect 500
  (uninitialized-property crash) on a malformed request back to the intended 400; no endpoint,
  authorization, self-approval or wire-shape change. Rollback: revert to the eager
  `SecurityIdentity` parameter.
- **2026-10-10** — **`ledger.close.inspect`: the frozen trial balance gets its own action (ADR-0337, #12496).**
  `GET /api/v1/ledger/periods/{type}/{date}/frozen-trial-balance` authorizes as `ledger.close.inspect`
  instead of `ledger.read`, so a policy can grant the attested statutory trial balance without every
  journal, live trial balance and control-account read (the pension company's ledger grants
  tax-reporting this action alone). **STRIDE-I/E:** no audience change on the bank's ledger — the verb is
  not `read`/`list`, so no base `*-read-any` rule reaches it, and `ledger_rest_ext.rego` names the
  previous holders explicitly: staff with OPERATOR/ADMIN/VIEWER/AUDITOR (`service-account-*` excluded)
  and the shared `openbank-services` client finrep reads it with. Measured with `opa eval` against the
  regenerated bundle: those five ALLOW; ROLE_COMPLIANCE, settlement, treasury, edge and tax-reporting
  DENY. Dropping the service-account exclusion, the shared client's `principal.id` line or its rule each
  turns `opa test` red. RBAC unchanged. Rollback: revert the annotation and the two rego reasons together.
  Same change: a cron job switched `off` no longer registers a workflow-liveness gauge (no security
  surface; removes a stale-alert source on instances that run without it).
- **2026-10-11** — **The 8443 listener no longer accepts a client certificate as a login (#12511).**
  `client-auth: required` (2026-09-20 entries above) also registers Quarkus's mTLS authentication
  mechanism, which turned any certificate the private CA had signed into an authenticated
  `SecurityIdentity`: a workload holding a fleet-CA certificate and NO bearer reached `/api/*` as a
  logged-in principal (measured: 403 from authz instead of 401). `%prod` now restricts `/api/*` to
  `auth-mechanism: bearer` (the #12506 pattern), so the certificate is transport authentication only and
  the OIDC bearer is the only identity a route or OPA sees, identically on 8443 and the plain port.
  **STRIDE-S/E:** closes a spoofing / elevation path; callers are unaffected because every 8443 caller
  already sends its own bearer. Proven by `LedgerListenerAuthParityIT` (production listener shape, real
  HTTP; 1 of 4 failing without the change, 4 of 4 with it) and gated fleet-wide by `mtls-bearer-only`.
  Rollback: revert the commit (re-opens the path).
- **2026-10-12** — **Second deployment: the pension company's own books (`ledger-pension-co`, ADR-0337, #12500).**
  Same image, separate namespace `ledger-pension-co`, its own CNPG cluster, Redis and private-CA TLS
  listener. **Trust boundary:** ingress
  to ledger-service is generated by `gen-network-policies.py` and admits only `tax-reporting` (its
  `PENSION_COMPANY_LEDGER_URL`, HTTPS 8443), `admin-ui`, the same namespace, and the platform
  management edges on 8085; Keycloak's allow-list gains the namespace for token validation.
  **STRIDE-E/I:** the instance bundle adds `ledger_pension_co_rest_ext.rego`, which grants
  `ledger.close.inspect` (the frozen statutory trial balance) to `service-account-openbank-tax-reporting`
  with `ROLE_API`, using `machine_named` to bind the exact username to the verified machine flag
  and matching client ID. Only an absent flag retains the shared Phase-1 name compatibility; an
  explicit person flag, mismatched/missing client ID, or malformed flag cannot borrow the grant.
  The `prohibited` veto denies every other machine or unclassified caller, including renamed machines
  carrying staff roles, and preserves the existing `service-account-*` veto even with a contradictory
  person marker on this instance — so the shared `openbank-services` client, which base
  `operator-read-any` and `service-ledger-post` would otherwise admit, reaches nothing here. Staff rules
  are the bank ledger's, unchanged. **Tampering/DoS:** every bank-only job (outbox dispatch, tie-out,
  FX revaluation, accounting-day lock, Kafka) is switched off and the `ledger-instance-switches-off` gate
  derives the switch list from source and fails if any is live. The chart of accounts is applied by a
  Flyway callback script mounted from a ConfigMap into this instance only, so no pension account reaches the
  bank's database. Rollback: delete the Argo app and its namespace; the bank's ledger is untouched.

- **2026-10-17** — **The ledger owns the accountingClass -> GL account map; journal legs may name a class instead of an account (ADR-0341 D3).** Migration `V32` adds `accounting_class_gl_map` (class, role, currency -> GL account, unique per triple, role CHECK-closed), seeded from the same accounts the treasury and billing services used to name by literal code (looked up BY CODE, because `V29` may re-key `1001`; the migration aborts if any of the 35 rows cannot be seeded, and ALSO if any row's currency differs from its GL account's, because the ledger refuses such a line and the row could only ever answer 422; CZK fee legs resolve to the same 2100/4003 billing always posted, non-CZK fees debit their own control account 2101-2103 and have no fee-income row, since the chart has no non-CZK fee-income account -- and billing's old fixed CZK accounts never posted a non-CZK fee either). `POST /api/v1/journals` lines accept `accountingClass` + `accountingRole` as an alternative to `glAccountId`, resolved by `AccountingClassService` with the leg's own `currencyCode`; `GET /api/v1/accounting-classes[/resolve]` is the read side (reuses `ledger.read`, so no new OPA action or grant; openapi 1.26.0 -> 1.27.0, additive: `glAccountId` stops being required, which relaxes the request). **STRIDE-T (a product's money lands in the wrong account):** the map is DATA changed only by a reviewed migration on a money-path service (two approvals, this threat model) -- there is deliberately no runtime write path, so re-pointing a product's postings is no easier than editing the chart; a leg naming both an account and a class, or neither, is a 400, and an unmapped (class, role, currency) is a 422, never a default account (`AccountingClassGlMapIT`, `AccountingClassServiceTest`). **STRIDE-R:** resolution happens before the journal is built, so the stored line carries the resolved `glAccountId` exactly as a literal-id post would -- the journal, its idempotency key and its outbox events are byte-identical (`AccountingClassGlMapIT` posts both ways and compares). **Residual:** the vocabulary lives in three places that must agree (catalog pack enums, this table, the posters' constants); `AccountingClassGlMapIT` pins the table and treasury's `PostingJournalsUnchangedTest` pins the poster, but nothing yet pins the catalog enums to the table. Rollback: `DROP TABLE accounting_class_gl_map`; posters that send `glAccountId` are unaffected, posters that send a class need their previous release.

- **2026-10-19** — Day-close participant enforcement is owned by `AccountingDayService`, for both scheduler and manual operator CUTOFF → TIED_OUT transitions. Callers cannot omit a required participant set; the existing repository day lock and atomic completeness check remain. Missing/REFUSED participants require a valid report or explicit WAIVED record with operator identity and mandatory reason. The default stays shadow; no enforcement activation is authorized. Pure service tests model the persistence contract; HTTP/DB test source uses a test security identity and does not establish JWT signature validation or live identity configuration.

- **2026-10-19** — Automatic interest day-close report reasons and new aggregate warnings export only dates, counts and fixed categories, excluding raw exceptions and customer/account/product identifiers. Operator identity and a reasoned waiver remain retained audit personal data and require GDPR review. This does not anonymize older per-account logs or authorize enforcement activation.

- **2026-10-19** — A day-close waiver checks the existing verified-person classifier even when OPA is advisory. Audit attribution requires a nonblank authenticated JWT subject, rejecting missing or unreadable subjects instead of using a display name. Report-service identity binding and existing GitOps enforcement remain unchanged. Pure guard tests do not prove HTTP RBAC, token signatures or live realm configuration; the OIDC HTTP regression must still run in native CI.

- **2026-10-17** — **Listener and header config now inherited, values unchanged (#13137).** This service's `application.yaml` no longer declares the HTTP security response headers (`quarkus.http.header.*`) and the management listener (`quarkus.management.*`: port 8085, host 0.0.0.0, root `/q`). The same values now come from the fleet default `openbank-libs-runtime/src/main/resources/application.yaml`, which is on the classpath at a lower precedence than the service file. **No trust-boundary change:** the effective per-key config was asserted identical before and after, and a `@QuarkusTest` config dump on ledger-service matched key for key. **Residual risk:** a later edit to the shared default now changes this listener and these headers too; such an edit is a fleet-wide boundary change and must update every affected threat model. Rollback: revert the commit.

- **2026-10-22** — **Per-currency fee-income accounts (#13226).** Migration `V34` adds leaf INCOME accounts 4004 (EUR), 4005 (USD), 4006 (GBP) with stable ids `a0..<code>`, following the chart's existing one-account-per-currency families (2100-2103, 4010-4013, 1990-1993), and maps `FEE_INCOME_ACCOUNT`/`FEE_INCOME` to them by code. Fee income is booked in the fee's original currency; FX revaluation of those balances is out of scope. **STRIDE-T:** the map stays migration-only data (no runtime write path); V34 aborts unless `FEE_INCOME_ACCOUNT` is mapped in exactly the currencies `CUSTOMER_DEPOSIT_DEMAND` is (derived, today CZK/EUR/USD/GBP) and every map row's currency equals its account's, so it cannot ship a row that only ever 422s; an unmapped currency (e.g. CHF) is still a 422, never a default. `AccountingClassGlMapIT` pins the golden table (39 rows), resolves each new triple, and posts a real EUR fee journal by class against Postgres, asserting it lands balanced on 2101/4004 in EUR. No new endpoint, OPA action or grant. Rollback: in V34's header (only while no journal line references 4004-4006).
- **2026-10-23** — **`lending` declared as a day-close participant (#13167, ADR-0342 D2).**
  `openbank.ledger.close.participants.lending.principal = service-account-openbank-lending`, matching
  `rules.yaml: close_participants` (`check-close-participants.py`). **The participation PUT now has
  its own action, `ledger.close.participate`** (review of #13708): `CloseParticipationResource`
  authorizes as it instead of `ledger.create`, and `ledger_rest_ext.rego: service-close-participation`
  grants it per account for that account's ONE participant (`input.resource` is the path's
  participant): interest -> `interest`, lending -> `lending`. No staff role, no shared client and no
  other ROLE_API account reaches it (rego tests; removing the resource binding turns one red), so a
  participant never needs a journal-create grant to report, and a journal poster cannot report for a
  participant it is not. Measured with `opa eval` against the regenerated bundle: lending/interest
  allowed for their own name, denied for each other's and for the shared client. Interest keeps
  `ledger.create` for its journals; its reports now ride the new action. The ledger-pension-co bundle
  embeds the same ext (its participants mode is `off`).
  **STRIDE-S:** a `lending` report from any other principal is 403. **STRIDE-D:** under `enforce` a
  lending outage would hold every day in CUTOFF until it reports or an operator waives; the mode stays
  `shadow` (counting `would_hold`) and flipping it remains an owner step. `DayCloseParticipantsIT` now
  has every non-interest declared participant report RAN, read from the live config, so its interest
  scenarios cannot turn vacuous as participants are added. Rollback: remove the entry.
- **2026-10-23** — **`billing` declared as a day-close participant (#13167, ADR-0342 D2), with its own grant.** `openbank.ledger.close.participants.billing.principal = service-account-openbank-billing`, matching `rules.yaml: close_participants`. Billing holds no `ledger.create` on its own identity (its journals ride the shared `openbank-services` principal), and gets none: it is one more entry in `close_participant_accounts`, so its identity may perform `ledger.close.participate` for the participant `billing` and NOTHING else (review of #13709 replaced an earlier generic `ledger.create` grant). **STRIDE-E:** `opa eval` on the regenerated bundle: billing allowed `ledger.close.participate` for `billing`; denied it for `lending`; denied `ledger.create` and `ledger.read`; the shared client denied participation. Rego tests cover every journal action and turn red if billing is mapped to another participant. **STRIDE-S:** a `billing` report from any other principal, the shared one included, is 403. The mode stays `shadow`. Rollback: remove the entry and the rule, then regenerate the bundles.
- **2026-10-25** — **`treasury` declared as a day-close participant (#13167, ADR-0342 D2).** `openbank.ledger.close.participants.treasury.principal = service-account-openbank-treasury`, matching `rules.yaml: close_participants`. Treasury reports on the identity it already posts journals with. It is one more entry in `close_participant_accounts`, so it gains `ledger.close.participate` for the participant `treasury` and nothing else; its existing `service-treasury-ledger-post` (`ledger.create`) and `service-treasury-ledger-read` rules are unchanged. **STRIDE-E:** `opa eval` on the regenerated bundle: treasury allowed for `treasury`, denied for `interest`, `lending` and `billing`; lending, billing, the shared client and another ROLE_API account denied for `treasury`; treasury still denied `ledger.reverse`. Rego tests turn red if the treasury entry or the resource binding is removed. **STRIDE-S:** a `treasury` report from any other principal is 403. **STRIDE-D:** under `enforce`, a treasury outage would hold every day in CUTOFF until it reports or an operator waives the day; the mode stays `shadow`. Rollback: remove the entry and the map key, then regenerate the bundles.

### Raw history snapshot boundary (ADR-0352 preparation)

- The additive snapshot endpoint reuses the existing ledger-list RBAC/PDP boundary; it grants no customer read, posting or reversal capability. Captures may contain account identifiers, amounts and authenticated submitter identifiers, so they are protected read-caches, not public metrics or product definitions.
- Optional typed origin is explicitly an unverified assertion by the already-authorized writer. The ledger binds the submitter from its authenticated security context; request data cannot supply that identity. It does not authenticate economic EventKind, establish origin allowlists, or make classified history complete. Producer correlation/authority verification remains a separate dependency.
- MVCC capture and stable immutable ordinals prevent newer postings, repeated first pages or partial page sets from being accepted as the captured whole. Consumers must check account/currency/window, entry count and full record digest; a missing source or interrupted response cannot prove an empty history.
- Copied facts are linked to every opening/window source. Source erasure invalidates copies; detached sources make reads unavailable and the existing partition lifecycle purges the raw copies. No independent retention extension or legal-hold override is authorized. These controls require real concurrent PostgreSQL, source-deletion and partition-lifecycle tests before delivery; no local/hosted PASS is claimed by this note.
- Snapshot capture and its idempotent result binding commit in the same PostgreSQL transaction. The binding frames the operation and authenticated caller/key scope, stores digests rather than the request or a financial response, and expires after the existing 86,400-second lifetime without replay renewal. Replays revalidate the retained source-linked manifest. Erasure clears its foreign-key reference and subsequent replay is 410, never a new capture under the unexpired key. An explicit EMPTY result stores only its original opaque identifier, observation instant and database-view metadata, so source erasure cannot be mistaken for an empty financial history. These digests and identifiers are not claimed to be anonymous.
- Expired replay metadata is removed on access and by minute maintenance; physical cleanup can lag during an outage. This metadata has no independent financial response body in Redis. A contending or failed transaction rolls back both copied facts and replay binding; loss of the HTTP response after commit must replay the original result. Real HTTP/PostgreSQL erasure, contention, rollback and response-loss regressions must verify these claims before delivery.

### Synthetic taint request carrier (#4348, #14058, #14059)

- **Required-origin posting (#7284):** `POST /api/v1/journals/synthetic` applies the existing
  ledger.create policy and checks the trusted taint before opening a journal write. The verified
  `openbank-transaction` client has a method-scoped relay on this method and
  `POST /api/v1/journals/booked` through the existing `@SyntheticTaintRelay` mechanism; this does
  not claim that these are the only relay methods for every caller. Ordinary `/api/v1/journals`
  remains non-relaying for this client. The synthetic route retains `ROLE_API` or `ROLE_OPERATOR`;
  the booked route is `ROLE_API` only. Both retain OPA `ledger.create`. The booked route also checks
  the Transaction workload identity and requires the supplied synthetic flag to match the verified
  taint decision. The Transaction relay is disabled by default and requires an explicit configured
  source/target pair. When enabled, it accepts exactly one debit and one credit between those two
  accounts at 0.01 CZK in both native and base amounts. Ordinary booked journals marked real and
  without a taint header remain unchanged. The service-wide allowlist remains unchanged. The ledger
  binds idempotent replay to the journal's stored classification,
  including a request that lost a concurrent duplicate race.
- **Classification integrity:** a false synthetic flag can include canary activity in real-only
  ledger views; an unjustified true flag can exclude real activity. Fail-to-real rejects untrusted
  self-exclusion but is not a universally safe accounting fallback for a trusted canary.
- **Trust boundary:** `SyntheticTaintRequestFilter` accepts the header only from a verified
  service-account JWT named in the exact trusted-principals allowlist or from a verified client
  named by `@SyntheticTaintRelay` on the matched method. The relay is endpoint-scoped; it does not
  accept caller-supplied principal names or change `SecurityIdentity`. The filter copies the
  decision to the JAX-RS request property and `SyntheticTaintContext`; neither is
  caller-authoritative. Ledger RBAC and OPA authorization remain unchanged. No service-wide
  trust-list entry or role/action grant is introduced.
- **Request lifecycle:** the CDI request holder starts false, and accepted and declined paths both
  write it. `LedgerResource` uses OR with the legacy property, so either true value wins; an
  inactive CDI context is not an absent-holder fallback. Isolation and propagation across
  suspension are correctness obligations, not guarantees established by naming the scope.
- **Evidence and residual risk:** `SyntheticLedgerDimensionIT` checks real HTTP, persisted flags,
  untrusted taint and population views; `SyntheticTransferEvidenceIT` checks the Transaction relay
  with an empty trust list, PostgreSQL persistence, the configured account/amount fence, an ordinary
  booked real journal, the booked origin match, an unrelated API identity, and ordinary-route
  non-relay. These tests use Quarkus test identities and advisory OPA;
  `SyntheticTaintFilterTest` checks filter decisions with
  manually created holders. The original four HTTP tests also passed with the CDI read removed.
  The extended HTTP profile removes the request property only after the real trust decision and
  checks actual journal rows. A bounded asynchronous barrier overlaps trusted and ordinary POSTs
  before either ledger read, followed by a fresh ordinary POST. The five-test HTTP/JDBC run passed; removing only
  the CDI read fails both the sequential and concurrent synthetic-row assertions. This establishes
  the CDI read's role under controlled property loss, not the older image's loss mechanism or an
  absent-holder fallback. Test claims and advisory OPA do not verify production token signatures
  or enforced authorization. Issue #14058 still requires separate deployed acceptance.
- **Privacy and rollback:** the new carrier contains only the existing decision Boolean; it adds
  no identifier, credential, log field or retention store. Removing `@SyntheticTaintRelay` from
  `POST /api/v1/journals/synthetic` and `POST /api/v1/journals/booked` makes Transaction's synthetic
  requests to those two journal routes fail closed. The separate branch-payment relay remains
  unchanged; existing journal flags are not rewritten.
  Dedicated caller provisioning and trusted-principals configuration are separate work (#14060);
  live canary seeding and deployed acceptance remain separate operational decisions.

- **2026-11-08 — At-close participation evidence (#13167).** A monthly readiness read is protected by
  `ledger.read` and the existing authenticated read roles. A new additive table is written only
  inside the day-transition transaction, under the same day lock as participant reports and
  waivers; insert failure rolls back the state change and its outbox event. No update or backfill
  API exists. The snapshot records the configured participant principals, required jobs, latest
  reports and qualifying post-cutoff tie-out id. Later reports cannot retroactively repair the
  historical verdict. Missing evidence, disabled checks, waivers, declaration drift and unexercised
  monthly jobs fail readiness closed. Report identity checks and human-only reasoned waivers
  remain mandatory, including in advisory authorization mode. Job names are bounded and only
  RAN may attest them. Snapshots retain operator attribution and waiver reasons under the same
  audit-data access/retention obligations as participation history; no such values enter metrics.
  Rollback retains the additive table and history. This read does not activate enforcement,
  release deployment holds or attest pension-company/fund accounting mappings.
The retained verdict records reconciliation start and the committed journal count through its
business date. Writers take a shared advisory lock; only the short close capture takes it
exclusively, so normal postings remain concurrent. A run that overlaps a journal commit cannot
qualify. Monthly readiness compares the retained count to current immutable journal history:
backdated postings and reversals invalidate qualification without rewriting the original evidence;
postings dated after the evaluated day do not. Legacy runs without a read watermark stay unknown.
The count query runs over journal history and must be measured at production volume before
activation; the implementation does not claim a production latency or a completed live month.


### ADR-0365 — purpose-bound pension books

The pension fee endpoint rejects the bank, mismatched fund/book ids, unverified client identity,
changed source payloads, missing correction bases and untrusted synthetic classification. The
first receipt binds the database to its book; later configuration cannot reassign it. Idempotent
POSTED and NO_POSTING receipts remain distinct and retained after a software rollback.

Pension reconciliation compares the entire enabled own chart (including zero balances), rejects
foreign/disabled accounts with activity, and stores a read start plus committed journal watermark.
Independent verified interactive issuer subjects propose and approve once. The purpose-specific
OPA grants do not give the NAV producer generic journal posting, reversal or balance access.
Participation grants require the actual typed OPA resource: type `ledger` and the caller's own
participant id. Bare strings, another resource type and another participant fail closed. The bank
and pension policy fixtures use the same resource shape emitted by the runtime PDP adapter.
The registered runtime Flyway callback checks and binds database identity before any chart SQL.
Changing kind/id, reusing a pension database as the bank, or assigning an unbound database with
journal history fails startup. The company chart is the reviewed mounted source, selected by an
explicit script path; runtime Flyway location overrides alone are not discovery evidence.
At-close snapshots retain book identity; a bank verdict or another book's snapshot cannot qualify
this book. Exceptions remain attributable waivers and never qualify a month for promotion.

Residual: external source references are professional attestations. The implementation does not
prove their contents, approve a statutory chart or supply missing custody/payment adapters. Source
receipt hashes prevent transport replay from claiming newer work; they do not grant source actors
permission to invent a completed business job. Keep production rollout staged and observe a full
representative calendar month before considering enforcement.
The journal population check also retains an order-independent SHA-256 multiset fingerprint of
committed journal ids. Archive removal plus the same number of new postings cannot reuse a count
as proof. Its four exact numeric SHA-256 limb sums avoid materialising/sorting the whole set.
Capture computes this before excluding writers, under the transition transaction's relation lock,
then verifies the short count check under the writer barrier. Production-volume CPU and monthly
read latency still require measurement before rollout; this is a consistency check, not a signature.

A newer declared participant receipt also invalidates monthly readiness, including a refusal or
zero-journal run after close. Frozen reports are never replaced by later success; missing legacy
receipt sequences cannot prove that sources stayed unchanged. Stable source retries append no new
receipt and preserve the proof. Producers must refresh the current and immediately prior month,
including closed days, and explicitly revoke completion while source work is pending.

## Synthetic transfer evidence (#7284)

The dedicated proof identity has a separate read action and is verified again from its OIDC token.
Evidence requires exactly one posted synthetic journal with two legs matching the configured fixture
accounts and amount. The response carries the scoped posting evidence. Unknown, ordinary or
ambiguous journals produce the same absence response.

Sandbox GitOps projects the two account IDs from the same fixture-owned identity
entry used by Customer Edge. The references are optional and expose only those two
identifiers. The evidence resource produces no proof while either ID is absent.
The scoped reader credential and its authorization remain separate.

The suspended sandbox journey adds a Ledger ingress rule on TCP 8443 for the labeled
runner pods in the observability namespace. This narrows the new network path to that workload.
The runner's loopback proxy verifies the Ledger hostname and CA, and only the proxy mounts
its client certificate. It forwards the bearer for the scoped journal proof GET. Ledger still
checks the proof identity and the exact synthetic journal scope. Namespace egress is unchanged
by these policies. The local disposable mTLS test covers successful GET and denied missing
bearer, write method and unscoped path. Shared-cluster execution still needs verification.
Rollback suspends the runner and removes this ingress rule and the dedicated certificate.

### Period freeze lock enforced in sandbox (#15760 item 6)
- **Threat:** back-dating a journal into an already reported (FROZEN) month changes the live ledger
  without changing the reported figures (tampering, repudiation of reported numbers).
- **Before:** `LEDGER_PERIOD_LOCK_MODE` was unset, so the lock ran in shadow: the attempt was counted
  as `would_refuse` and posted anyway (detect-only).
- **Now:** the sandbox manifest sets `enforce`, so the posting is refused with `FrozenPeriodException`
  and the correction must be booked in the current open period. The 30-day shadow counter showed 13
  decisions, all `allowed`, none `would_refuse`.
- **Residual:** the code default in `application.yaml` stays `shadow`, so any environment that does not
  set the variable remains detect-only. Flipping the default is a follow-up once enforce has run in
  sandbox. Reversal routing and `evaluate()` are unchanged.
- **Tests:** `PeriodFreezeLockTest` (shadow records without refusing, enforce refuses).

## 2026-11-11 - Label key domain rename (no reach change)

The NetworkPolicies that admit or reach this service select pods by `open-bank.tech/*` label keys
(`plane`, `money-path-service`, `allow-internet-egress`, ...) instead of `openbank.io/*`. The project
does not own the `openbank.io` domain. The selectors and the pod labels they match move in the same
change, so every allowed peer, port and direction is unchanged: no new caller, no new egress, no new
listener. Residual risk: for the length of one Argo sync, a policy and the pod it selects can briefly
carry different keys. NetworkPolicy fails closed (unselected traffic is denied), so a mismatch drops
traffic rather than widening it.

## 2026-11-22 - Bounded lock wait in partition DDL (follow-up to #17101)

STRIDE-D (availability): partition roll-forward DDL needs ACCESS EXCLUSIVE on `journal_entries`; with no
`lock_timeout` a long transaction holding any lock on the parent made the DDL queue and every
one of the postings queue behind it. The DDL now runs under a transaction-local `lock_timeout`
(`openbank.ledger.partition.lock-timeout`, default 5s, must be > 0) and fails instead of waiting. No new
caller, endpoint, data or privilege. Residual risk: a lock held longer than the next tick means
repeated failed passes; no success is recorded, so the existing liveness alert fires. Rollback:
revert the change.

### Branch lending journal

Ledger resolves the optional establishment against its branch book register. Only the named Lending
client can supply the dimension for a disbursement. The journal and both lines commit with the
idempotency receipt. A replay with a different book or different financial terms conflicts, and a
reversal retains the book. Uncategorized historical entries retain their original attribution.

### ADR-0380 B2 projection evidence

The branch dimension in emitted/replayed events is derived from the immutable journal, never the caller's next
request or a mutable profile. The read-only branch snapshot uses the existing ledger.read authorization and
refuses an ambiguous multi-bank legacy scope. Branch register identity is immutable. This control detects wrong
allocation together with the independent account-context projection, including when the bank total balances.

## ADR-0380 B2: attributed cash and inter-branch clearing

The downstream Transaction writer (PR #17055) pins the authoritative account contexts before starting its payment workflow. A known branch cannot be paired with an unknown account or another bank. The new Account reader uses the named Transaction M2M client; its OPA grant is read-only and the adapter exposes only the id and booking context. Recovered activities use the stored route. Branch FX and transfers to unattributed legacy/home accounts fail closed pending their own route evidence.

Only the named Transaction principal can call the Ledger branch-payment endpoint. A durable key binds the bank, both account/book legs, dates, currency, amount, actor and synthetic origin. A row lock serialises competing retries; both journals, booked events and receipt commit in one transaction. A failed second book leaves neither money nor receipt. Receipt bindings and final journal ids are immutable. Ledger book registration rejects another bank. Existing journal reversals preserve book provenance; a historical one-sided clearing reversal recorded below the protected API creates a detectable reconciliation break.

Independent reconciliation checks every book and bank, native-currency clearing positions and each payment pair's elimination; opposite corrupt pairs cannot hide in the bank net. Synthetic journals are excluded from BUSINESS controls. Reader/schema deployment precedes writers, no historic attribution is inferred, existing projection and branch launch restrictions remain. Rollback stops new writers and retains contexts, receipts, journals and evidence.

The downstream branch workflow (PR #17055) is a new Temporal type: dispatch is asynchronous and recoverable from a persisted pending row. Its holds do not expire during an uncertain posting; hold/post/complete retries remain durable. This deliberately retains the reservation while operational stuck-saga controls report an unresolved operation, rather than returning funds that Ledger may already have booked.

Ledger accepts a synthetic-origin claim from the named Transaction client only on the dedicated `/api/v1/journals/branch-payments/synthetic` resource method. The matched-method grant requires a verified service-account JWT, and the handler rejects an absent trust decision. The service-wide ledger-seed allowlist stays unchanged. Ordinary journal routes continue to classify Transaction postings as business. HTTP tests cover both trusted carriers, ordinary journal classification and origin-bound replay. Rollback: remove the matched-method grant, which makes the dedicated Transaction synthetic path refuse the claim.

ADR-0380 B2 clearing control traverses the full reversal chain of each receipt journal at the requested entry-date cutoff. It cannot net a broken payment against another operation. The generic journal reversal refuses either leg on the inter-branch clearing GL with HTTP 409 before any journal or outbox write. The downstream Transaction corrections (PR #17055) post both counterpayment legs through the original atomic receipt mechanism. PostgreSQL reconciliation tests seed historical one-sided reversals below the protected API to verify pair elimination and date cutoffs.

## 2026-12-01 — Resource server pins the Keycloak token signature algorithm (#17700)

**Spoofing.** Quarkus OIDC selects the verification key by `kid` and, unless told otherwise, accepts any algorithm that key supports. While a realm still publishes its RSA key, an RS256 token therefore keeps verifying after the realm default moves to ES256 — so a party able to forge RSA signatures could still mint a token this service accepts. The deployment now sets `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM=ES256`, and the verifier refuses every token not signed with ES256. No new endpoint, caller, privilege, credential or event. **Availability:** a pinned verifier rejects RS256 tokens outright, so this is deployed only after both realms issue ES256 (verified by the cutover procedure in #17700). Rollback: unset the variable on the deployment.

## Reporting attribution rollout — #16356

A forged or incorrect company, approved context version, operating mode or branch on a
journal can produce a balanced report for the wrong accounting perimeter. The new
attribution shape is all-or-none, requires a branch identifier exactly for BRANCH,
and is retained on reversal and through journal persistence. V51 expands existing
rows with unknown attribution and preserves the posted-row immutability guard.

The initial rollout keeps attributed posting disabled. Source authorization and the
trusted admission producer must be verified before enabling it. A structurally valid
context alone does not establish approval or ownership of that context.

A reporting replay can also exhaust operational CPU, storage or connection budgets.
The pilot consumes a staged immutable export on an isolated worker with independent
storage. The source producer checks the approved manifest digest, scope controls,
sequence completeness and double-entry totals before publishing snapshots. The
three-million-customer drills remain diagnostic evidence because customer failures
persisted, including in a control without a reporting worker.

## 2026-12-02 — Restriction posting fence wired to a production enrolment path (ADR-0397 D2, #16324)

New inbound edge `PUT /api/v1/ledger/restrictions/{restrictionId}` (action
`ledger.restriction.apply`, `ROLE_API`, OPA admits only `service-account-openbank-legal-process`:
the single machine exception, the restriction owner projecting a decision already four-eyes
approved upstream; every other principal is denied and a rego test pins it).
It projects revisioned `Restriction` snapshots (openbank-libs-restriction) into
`ledger_restriction` / `ledger_restriction_account` under a per-account advisory lock, in one
transaction with a `RestrictionProjected` outbox row. `PanacheJournalRepository.save` and
`saveReversal` run `RestrictionPostingFence` inside the journal transaction.

- **Elevation / tampering (debit past a legal order).** A LEGAL restriction makes the the legal-process ADR (#17949)
  posting permit required for every debit of the covered pocket. A permit binds the account
  revision, the transaction, the exact posting intent (both legs, dates, amounts; for a reversal,
  the original journal id) and is consumed once per transaction and direction. Any restriction
  change advances the account revision and invalidates open permits. The revocation-vs-posting race
  is serialised by a separate per-account revocation advisory lock: postings take it SHARED and
  revocation EXCLUSIVE before taking the restriction lock (`LedgerPermitRevocationEnforcementOffIT`).
- **Stricter wins.** A non-legal FULL or PENDING restriction refuses the debit even when a permit
  exists. Non-legal LIMITED holds are Balance encumbrances and are not enforced here; the ledger
  does no amount arithmetic.
- **Fail closed, scoped.** Ordinary restriction state blocks only enrolled accounts. A revocation
  tombstone is checked for every debited account/currency/transaction, irrespective of enrolment
  or the legal-enforcement flag; a released forward posting is refused, while reversals remain
  exempt. An unenrolled debit therefore costs revocation and enrolment lookups plus the SHARED
  revocation advisory lock, but takes no restriction lock. There is no remote read, so an outage
  cannot freeze unrestricted customers.
- **Repudiation.** Restriction and account rows reject DELETE and non-advancing UPDATE by trigger;
  RELEASE rows are tombstones; permits keep verification, reservation and actor references.
- **Information disclosure (tipping-off, need-to-know).** The ledger stores `source` (it decides
  precedence: LEGAL permit vs a non-legal FULL block) and `legal_kind`, but never a reason: the
  endpoint answers 400 to a `reasonCode`, and the table has no column for one. Who may act is an
  opaque Party `representation_ref`, never a name. `RestrictionProjected` on the broadly read
  ledger topic carries ids, revisions and disposition only, never source, kind or amounts.
- **Information disclosure (consumers of `RestrictionProjected`).** The event's `disposition`
  (`PENDING`/`HOLD`/`RELEASE`) and ids still reveal THAT an account is restricted, which for an AML
  or seizure restriction is itself tipping-off material. It rides the single ledger topic
  `openbank.ledger.journal.posted`, so the control is who may read that topic: only internal
  reconciliation and back-office consumers named in the topic's Kafka ACL consumer allowlist
  (`KafkaUser` read grants). Measured 2026-12-02: the grants are aml, audit, balance and context
  (the staff complaint lens, whose consumer drops every type but `JournalPosted`); none is
  customer-facing and none consumes `RestrictionProjected`. A further, staff-only reader: kafka-ui's mTLS
  identity holds `Read` on the topic prefix `openbank.` (`kafka-ui-mtls.yaml`, message preview of
  business topics), so an operator with kafka-ui access can see a `RestrictionProjected` record.
  Accepted as staff-only residual risk: kafka-ui is cluster-internal (no Ingress), deliberately
  unauthenticated at the app layer, and reachable only from the messaging namespace and server-side
  from admin-ui (`kafka-ui.yaml` header). Access to it, or to admin-ui's Kafka view, must therefore
  be treated as access to restriction state. No customer-facing service
  (customer-edge, engagement, notification, mobile BFFs) may be granted read on this topic. A new
  consumer of this event type needs a threat-model entry of its own. Residual: the
  topic is shared with journal events, so a future consumer granted it for postings also receives
  restriction acknowledgements; splitting the event onto its own topic is the follow-up if that
  becomes necessary.
- **Protected funds (ADR-0397, §304b o.s.ř.).** `openbank.ledger.restriction.legal-enforcement-enabled`
  ships `false`: a LEGAL restriction is projected but the ordinary permit requirement stays off
  until Balance's protected-funds arithmetic, maker/checker caller and dedicated machine identity
  are delivered. Non-legal FULL/PENDING blocks are enforced regardless. Proved both ways by
  `LedgerRestrictionLegalEnforcementOffIT` (default) and `LedgerRestrictionFenceIT` (flag on).
- **Residual.** The permit endpoints have no production OPA grants, and no Balance caller is in
  this slice. The flag above must stay off until that follow-up is live. The endpoint pushes into
  the ledger rather than reading ADR-0397's account-service compacted projection; non-legal
  backstop sources must move to that topic with a freshness watermark.

## 2026-12-08 — Restriction permit REST contract and revocation evidence (ADR-0397 D2, #16324)

New default-denied inbound edges are `GET /api/v1/ledger/restrictions/accounts/{accountId}`
(`ledger.restriction.inspect`), `POST /api/v1/ledger/restrictions/permits`
(`ledger.restriction.permit`) and `POST /api/v1/ledger/restrictions/permits/{transactionId}/revocation`
(`ledger.restriction.revoke`), all behind `ROLE_API`. None has a production OPA allow reason. The
future grant must name a dedicated Balance identity, not the shared service client. These endpoints
do not deliver Balance's protected-funds arithmetic or maker/checker caller, and legal enforcement
remains `false`.

- **Elevation.** Permit issuance accepts a reservation and verification reference but performs no
  protected-funds arithmetic; it checks the current account revision, no PENDING restriction, one
  net debited pocket and the exact amount and posting intent. Under the same restriction lock, a
  forward permit also requires the absence of a revocation tombstone: neither a NONE nor a REVOKED
  release can be reauthorized, even at a newer account revision. Reversal permits skip that
  forward-release lookup. Idempotent replay compares the stored `valid_until` at PostgreSQL
  microsecond precision; a changed expiry is refused and an expired permit cannot be revived by a
  future-expiry replay. This is why an identity-scoped OPA grant is a prerequisite to activation,
  not a substitute for the Balance follow-up.
- **Tampering / repudiation (V55).** Revocation takes the account's EXCLUSIVE revocation advisory
  lock, then its restriction lock, and answers BOOKED from the journal before changing a permit.
  Otherwise it sets `revoked_at` only on expired, unconsumed forward permits. A CHECK and trigger
  make claim and revoke mutually exclusive one-way transitions. REVOKED and NONE insert an
  immutable `ledger_restriction_revocation` tombstone; UPDATE and DELETE are refused.
- **Race and enforcement-off safety.** Every debited account takes the corresponding SHARED
  revocation lock in sorted order before the tombstone lookup. Revocation therefore waits for an
  in-flight posting before reading the journal, and every later forward posting sees the release.
  The check runs even on never-enrolled accounts and with legal enforcement off; reversals are
  exempt. `LedgerProtectedAmountPermitIT` and `LedgerPermitRevocationEnforcementOffIT` cover the
  permit lifecycle, enforcement-off journal-first outcome, never-enrolled tombstone, lock race,
  FX currency matching and stale/mismatched permits through real REST and PostgreSQL.
- **Information disclosure.** Account inspection returns only enrolment and revision, never
  restriction terms, source or reason. Permit and revocation responses carry the supplied ids,
  issuance flag or closed outcome vocabulary, not customer balances or legal reasons.
- **Rollback.** Stop calling the new endpoints but retain the revocation-aware posting fence and
  V55's `revoked_at` column and tombstones as evidence. A pre-V55 application fence does not read
  the tombstones and is not a supported rollback target after any tombstone exists. Dropping either
  schema object while rows remain could allow a released debit to book again. A full application
  rollback with tombstones requires a separately reviewed database-enforced compatibility control;
  reverting only the application wiring is unsafe. No existing permit or restriction row is deleted.


## 2026-12-08 — ADR-0355 transaction worker environment preparation

Sandbox GitOps retains an immutable unversioned SDK 1.25.1 transaction worker and adds a versioned SDK 1.40 worker by copying the reviewed transaction API pod environment; API replicas disable only their Temporal worker and remain outbox dispatchers. For ledger-service this introduces no new inbound or outbound call, credential, OIDC role, Kafka topic/ACL, event schema or API listener. Existing transaction identity, authorization, TLS/OPA configuration and egress NetworkPolicies remain the controls for copied ledger references.

The worker Deployments are not API Service endpoints. Their worker-specific ingress admits only observability to management port 8085. Residual risk is incompatible or pinned workflow execution and copied dependency availability, owned by the transaction runbook; this documentation does not establish live connectivity or acceptance. Routing activation, API promotion and drainage remain owner-only, and no rollout or Temporal routing change has been executed.

## 2026-12-11 — Balance machine identity for the restriction permit actions (ADR-0397 D2, #16324)

**What changed.** `ledger_rest_ext.rego` gains `service-balance-restriction-permit`, admitting
`ledger.restriction.inspect`, `ledger.restriction.permit` and `ledger.restriction.revoke` for one
principal: `service-account-openbank-balance` (Keycloak client `openbank-balance`, ROLE_API only),
bound through `machine_named`, so the token's client id must match. Before this rule no principal
was admitted and the Balance-funded permit path answered 403 with OPA enforced.

**Spoofing / elevation.** The grant is identity-pinned in the service rego, never a
`role_action_matrix` entry, so no staff role and not the shared `openbank-services` client reach
it; the rego tests assert denial for the shared client, other service accounts, staff
(OPERATOR/ADMIN), the edge client, a roleless user and an anonymous caller, and for a token whose
client id does not match the pinned name. `ledger.restriction.apply` stays ungranted (the
restriction owner's identity lands separately), and Balance's identity holds no journal action.

**Blast radius.** A leaked `openbank-balance` secret lets the holder read an account's enrolment
flag and revision, request a permit for a posting that still has to pass the revision, pocket and
amount checks and be posted by a journal writer, and revoke unconsumed permits (a denial of a
pending debit, recorded as a tombstone). It grants no posting, reversal or restriction change.
Rotation is the Keycloak secret plus its KV entry; no other client depends on it.

**Four-eyes (ADR-0155).** `ledger.restriction.revoke` matches the money-path four-eyes verb list.
`rules.yaml: four_eyes.exemptions` exempts exactly `service-account-openbank-balance` for this one
action, because Balance revokes only inside its own maker/checker release
(`LegalDisbursementReleaseService.approve`): a `ROLE_LEGAL_SUPERVISOR` requests and a DIFFERENT
`ROLE_LEGAL_APPROVER` approves, and only then is the ledger asked to revoke. A second human gate
at the ledger would park every approved release. The client is dedicated (no human-reachable flow),
the exemption is action-specific, and every other caller of revoke stays four-eyes-flagged (rego
tests both directions).

## 2026-12-12 — legal-process granted `ledger.restriction.apply` (ADR-0397 D5, #16324)

**What changed.** `ledger_rest_ext.rego` gains `service-legal-process-restriction-apply`, admitting
`ledger.restriction.apply` for one principal: `service-account-openbank-legal-process` (Keycloak
client `openbank-legal-process`, ROLE_API only, `SA_SCOPED_M2M_CLIENTS`), bound through
`machine_named`. This is the single machine exception ADR-0397 D5 records; before it no principal
was admitted and the rego test asserted that.

**Spoofing / elevation.** Rego tests assert the rule fires for that principal (removing it reddens
the suite), and deny the shared client, Balance, other service accounts, staff, an anonymous
caller, a human token named like the account, and the legal-process id under another client id
(empty, `openbank-services`, `openbank-balance`). The identity reaches no other ledger action
(permit, inspect, revoke, journal, close). `apply` is not a four-eyes verb, so no exemption is
added: the four eyes happen in legal-process before the call.

**Effect today.** `openbank.ledger.restriction.legal-enforcement-enabled` stays `false`, so an
enrolled LEGAL restriction blocks nothing at the ledger until S2b; the projection exercises the
path and the revision fence only.

## Synthetic adjusted close

An operator could try to disguise an unrelated break, reuse a forward journal,
or approve a different evidence set. The optional sandbox verifier requires
synthetic bank-only postings, complete historical coverage, one dedicated
two-leg correction per source, matching watermarks and a clean subsequent
control. Two separate database logins from accounting and risk review the same
snapshot. A later source report, journal or tie-out invalidates the reviewed
snapshot before commit. The dedicated adjusted-close operation requires the same operator role and ledger.approve policy as the authenticated transition
and emits the ordinary day event. ADJUSTED is terminal and confers no ordinary
close attestation. The verifier has no payment or posting operation.
Database administrators and identity provisioning remain trusted. Deploy the
installer only under the isolated-owner and schema restrictions in the
[operator guide](../../openbank-ledger-service/sandbox/adjusted-close/README.md).
Coverage includes AccountingDayTest, AccountingDayParticipationTransitionTest
and the disposable PostgreSQL suite in sandbox/adjusted-close.

On shared test banks, a cluster administrator independently attests the database
OID, name and cluster system identifier. The registration is checked in each proof.
Restoring a physical copy requires removal of its inherited registration before use.
The full journal population contributes to both watermarks. Source and correction
must each be synthetic. Unassigned control lines from any origin block reconciliation
unless fully matched. Review and decision records reject updates, deletes and
truncation. Daily participation retains the job subset for later monthly examination.
Missing source receipts block the adjusted path. A billing skip needs an
independent controller to attest the applicable calendar and empty source cycle
against a specific dated run. The digest anchors the signed external evidence.
The verifier alone cannot prove its contents. Accounting and Risk must verify
them under a write freeze. A disabled worker alone proves nothing about work due.
The skip retains its original outcome and cannot prove monthly job execution.

### Refusal scope and transactional retry

A participant refusal is checked under the day lock. Ordinary close still blocks
on the refusal. Only the dedicated adjusted route can submit the full current
receipt to the installed verifier. The verifier checks the declared jobs and
the authenticated reporter again at commit. Without a verifier, a matching
decision, or a successful outbox insert, the version, status and evidence must
roll back together. The HTTP regression drives the resource against PostgreSQL.

### Historical source reconciliation in the optional verifier

A source owner might reuse an old case, miss an exposure or mask an amount
difference with an offset. Only a narrowly recognized source refusal can match
the latest full report and source run. The append-only case requires a distinct
source custodian, complete counts, equal totals and no pending work. Revoked or
overlapping custody fails closed. Ledger locks the case set through commit.
Independent accounting and risk signers must authenticate the dated external
case and retained history and reconcile individual items. SQL cannot verify the
external signature or detect a false source attestation by itself. Keep roles
disjoint and stop on incomplete historical coverage. No failed report becomes
successful or qualifies for normal monthly readiness. The PostgreSQL fixture
tests both source cases, altered inputs, role separation and chronological retry.

## 2026-12-18 — Admit the factoring namespace on the network path

The `ledger-service` ingress policy admits the `factoring` namespace on both application ports: the
private-CA mTLS listener (8443) and plain HTTP (8101). The manifest in Git uses 8443; the running sandbox
pods still use 8101. The caller is the sandbox factoring proof of concept `openbank-factoring-service`,
which is in this tree and posts journals through that client.

Network access grants no action. The caller must present its own Keycloak identity (`openbank-factoring`), and OPA
decides. `ledger_rest_ext.rego` already grants that identity `ledger.create` and `ledger.read`
(`service-factoring-ledger-write`). Other ledger actions stay refused for that identity. This slice
keeps `openbank-factoring-service` off `rules.yaml: money_path_services`.

Residual risk: the policy admits every pod in that namespace, not only `factoring-service`, and 8101 stays open to it, as
for the other callers. Rollback is a revert.

### Isolate company verification from journal authority (#20757)

The factoring pod can now reach KYB on TCP 8443 in addition to the ledger. A compromised caller
could try to pass a verified registration or a credit decision off as posting authority. Neither
is an input to the ledger's client grant. The KYB lookup and the two-person limit decision create
no journal. Keep the synthetic marker, factoring caller check and account bindings on the posting
path. When reviewing the egress change, compare the ledger peer and port with the earlier policy.
If the company lookup fails, withhold the projection. Do not retry a journal to repair a read.

## 2026-12-18 — Factoring and transaction identities (sandbox)

**What changed.** `ledger_rest_ext.rego` gains `service-factoring-ledger-write` (`ledger.create` and
`ledger.read` for `service-account-openbank-factoring`) and `service-transaction-record-only-ledger-read`
(`ledger.read` for `service-account-openbank-transaction`). The factoring account joins
`openbank.synthetic.trusted-principals`. Factoring is in this tree as `openbank-factoring-service`,
and `gen-network-policies.py` admits the `factoring` namespace from that in-tree workload.
`OUT_OF_TREE_CALLERS` is empty. The realm
template declares its client with `ROLE_API` only, and the secret's source is recorded in
`keycloak-realm-import-secret-sources.yaml`. The workload reads that secret through
`factoring-service-m2m-oidc` in namespace `factoring`.

**Elevation.** Both rules bind the account name to the verified client (`machine_named`). Rego tests
deny factoring every other ledger action (reverse, list, trigger, replay, approve, close,
restriction) and a token that carries only one half of the identity; dropping either grant, or adding
an action, reddens the suite. Transaction stays denied on list. The pension-company ledger reuses
this rule file but prohibits every machine it does not name, so neither grant reaches that book.

**Synthetic marking (the trust entry).** The factoring client marks every request synthetic. The entry
makes the Ledger book its journals as synthetic, outside the regulatory aggregates.

This is for synthetic data only, in the sandbox. The next entry binds factoring's journals to synthetic
accounts in ledger-service. The trust entry is an
exception with an end date: `check-synthetic-customer-identity.py` admits the name in
`ledger-service.yaml` only, refuses it in every other manifest, and fails after that date until the
name is removed, bound or consciously renewed. The second ledger instance (pension company) sets no
trusted principals.

**Transport to Temporal.** The Temporal frontend admits `factoring-service` pods only, on TCP 7233.

**Information disclosure.** `ledger.read` carries no ownership condition, as for settlement and treasury.
The account binding is the place to narrow it for factoring.

**Rollback.** Revert the rules, the trust entry and the caller declaration together. Posted journals stay.

## 2026-12-18 — Factoring journals bound to configured accounts (sandbox)

**What changed.** `FactoringJournalBindings` runs before every journal posting. For the verified
`openbank-factoring` client (`azp` and account name together) it requires a synthetic journal and, on
each line with a `subAccountId`, a `SIDE:account` pair from `openbank.ledger.factoring-bindings`. A
mismatch is HTTP 403, before anything is stored.

**Fail-closed configuration.** With absent, blank or malformed configuration no factoring journal is
accepted: the answer is a retryable HTTP 503, so a missing setting does not make factoring record an
already posted journal as failed. Nothing else is affected. Malformed entries are logged as an ERROR at boot. The sandbox value
holds two synthetic accounts and is set in the GitOps manifest of the bank ledger. The pension-company
ledger sets none.

**Repeated journals.** The check runs before the lookup of a stored journal, so a repeated request is
decided by the setting valid now. Two cases therefore answer 403, which factoring treats as final, for a
journal that is already posted: its pair was removed or changed afterwards, or the client is missing from
`OPENBANK_SYNTHETIC_TRUSTED_PRINCIPALS`. Nothing is posted twice and the stored journal stays. Operator
rule: before removing or changing a pair, make sure no factoring accounting work is pending.

**Scope.** The check covers customer accounts only. General ledger lines, which have no `subAccountId`,
are not checked. Reversal is not available to this client: `ledger_rest_ext.rego` does not grant it, and
its rego test covers that. Reads are unchanged.

**Other callers.** Their requests are not inspected by this check. Unit tests cover the generic, the
synthetic and the attributed posting route.

**Rollback.** Revert the code and the setting together. Posted journals stay.

## Factoring reserve and control-account reconciliation (#20341)

A balanced factoring journal can still break deposit tie-out if an advance names the
customer but a second credit on the same deposit control omits the customer dimension.
The ledger validates every line against the loaded GL classification for factoring commands,
reserved keys and the authenticated factoring origin. A missing customer dimension on
a control leg fails before entry numbering and creation of a new posting intent. The
existing check for a dimension on a non-control GL remains in force. A retained reserve
belongs on a separate approved liability until release, outside booked customer deltas.

The check applies to new factoring entries. Existing immutable journals retain their
replay rules. Other posting producers need separate compatibility review before a global
mandatory dimension can be introduced. Historical breaks need independent reconciliation
and approval of any compensating entries. Never edit posted journals or reopen locked days
to make the tie-out pass.

A distinct but misconfigured UUID could redirect reserve to another account. Ledger
checks each new factoring leg against the CZK bank chart before reserving its intent.
Only funding can credit liability 2210. Only recourse, credit notes and release can
debit it. Fee income 4003 is restricted to funding credits. This check binds the
account classification and direction, while the originating service owns pricing.

The operation and source reference are parsed once before allocating a number on
both posting routes. An unknown operation, extra field or empty reference cannot
select a payable direction. An exact historical replay retains its stored facts.
The retained leg never emits a customer balance event. The isolated posting
intent test checks funding and credit-note retries against both the GL and the
customer outbox, including a disabled chart row and a wrong-direction entry.

A factoring deposit-control leg without a customer dimension is the journal shape of the previous
factoring worker, which treats a 4xx as final. The ledger answers 503 instead, before numbering or
reserving an intent, so the same key posts once the caller is upgraded. It accepts nothing it
refused before. The cost is that a permanently outdated caller retries until it is upgraded.

### Independent review of a paused request (#20857)

The service admits ‘ledger.reverse’ on
`/api/v1/journals/approvals/{id}/review`. A stale page, a different domain,
a duplicate vote or a second staff login for the maker must not authorize a retry.
GET and PATCH use the existing checker role and domain authorization. The
review handler requires a human maker, verified person separation and a
strongly authenticated human checker. Compare the immutable action, creation
time and request fingerprint with the pending row before the atomic vote.
A vote cannot invoke the original handler. The maker must resubmit the exact
command under native policy. See the shared ReviewedApprovalsTest and the
Admin UI disposition tests. Audit references only, keeping evidence and staff
identifiers out of client logs. Rollout depends on the domain gate in #15748.

<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-legal-process-service

- **Date:** 2026-12-02
- **Status:** Lightweight STRIDE (ADR-0030 D2). Not a money-path service: it records and reviews
  incoming legal documents and publishes no legal effect (no freeze, no posting).
- **Purpose:** intake of legal-process documents (enforcement orders, court and authority
  correspondence) delivered to the bank's Czech data box (ISDS), with an operator review queue.

## 1. Data flow

```
[ISDS ws1 (HTTPS, SOAP)] <--list / signed download / signed delivery info-- [legal-process-service] --JDBC--> [Postgres]
[operator (admin UI)] --OIDC bearer--> [legal-process-service REST] --OPA sidecar--> allow/deny
```

- **Trust boundaries:** ISDS → service (TLS; client certificate in PRODUCTION, password only on the
  public test environment); operator → service (OIDC audience-bound token, role + mailbox grant,
  OPA `@Authorize`); service → Postgres.
- **Assets:** signed originals (personal data of debtors, case data — `restricted`), signed delivery
  info (legal delivery evidence), the ISDS credential / client key, the review audit trail.

## 2. STRIDE

| Threat | Control |
|---|---|
| **S**poofed ISDS message (forged sender/content) | CMS signature verified against configured ISDS trust anchors (PEM bundle from the deployment, never the repo); RFC 3161 timestamp verified when present; result persisted per artifact (`legal_isds_signature_check`). Unverified content is never parsed: extraction yields `MANUAL_REVIEW` with no metadata. No trust anchors ⇒ everything UNVERIFIED (fail closed). |
| Spoofed operator | OIDC with `audience` pinned; legal staff roles (legal-orders operating model, PR #17943, D5) (read: any of INTAKE/OFFICER/APPROVER/COUNSEL/SUPERVISOR; evidence and extraction: INTAKE/OFFICER/COUNSEL/SUPERVISOR; assignment: INTAKE/SUPERVISOR); mailbox scope from deployment config `legal.inbox.mailboxes` (D5 has no per-mailbox role); OPA `@Authorize` (`legal.inbox.*` actions) on every endpoint (advisory until shadow window ends). |
| **T**ampering with stored evidence | Originals stored byte-for-byte; delivery-info versions and signature checks are append-only (DB triggers reject UPDATE/DELETE); digest-keyed duplicate/conflict detection at intake. |
| **R**epudiation | Every read audited: receipt reads/downloads/extract/assign in `legal_inbox_audit`, list and run-history reads in `legal_inbox_access_audit`, all in the read's own transaction. |
| **I**nformation disclosure | Responses `Cache-Control: no-store`; mailbox scoping in SQL; logs carry the mailbox key, run id and failure kind only — never a message id, subject, sender or body. |
| **D**enial of service | 40 MiB response cap, 25 MiB original cap, XML parser with DTDs/external entities disabled, 8 KiB request body cap; discovery pagination with window halving so a busy mailbox slows but never stops intake. |
| **E**levation | PRODUCTION polling requires an explicit switch AND certificate auth AND a non-`test-` mailbox key, validated at startup (`@Startup`); secrets only from Optional config/env. |

## 3. Known gaps (follow-ups)

- **Revocation is not checked** (no CRL/OCSP): the recorded reason is
  `VERIFIED_NO_REVOCATION_CHECK`, stated as such.
- Signer key-usage / ISDS-specific certificate policy OIDs are not enforced beyond chaining.
- Whether automated download by this service constitutes acceptance ("login") under §17 — and so
  starts legal delivery — is an open **legal** question; see the PR / service CLAUDE.md.
- Fiction-date weekend/holiday shifting is not modelled; the unshifted date and inputs are stored.
- OPA runs advisory (`AUTHZ_ENFORCE=false`) until the policy's shadow window; gitops manifests
  (deployment, CNPG database, OPA bundle, secrets) are not yet written.

<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->
# Threat model — openbank-libs-restriction (`com.openbank.libs.restriction`)

- **Date:** 2026-12-02
- **Status:** Lightweight STRIDE (ADR-0030 D2). A shared library, not a service: no endpoint, no
  credential, no datastore. **Money-path by consequence**: the ledger posting fence decides from it
  whether a debit needs a permit or is refused.
- **Purpose:** One `Restriction` type for LEGAL, FRAUD, AML, OPERATOR and PARTY_STANDING holds
  (ADR-0397 D2), its complete-snapshot revision fence (`RevisionGuard`) and the ledger rule
  (`LedgerRestrictionPolicy`). It holds NO amount arithmetic: available / blocked / protected
  amounts are Balance's (ADR-0039, ADR-0395 D2).

## STRIDE

| Threat | Mitigation |
| --- | --- |
| **Tampering / replay** — an old HOLD resurrects a released restriction, or an old RELEASE lifts a newer HOLD | `RevisionGuard`: lower revision is STALE, equal revision with different content is CONFLICT; RELEASE is a retained tombstone. Exhaustive delivery-order test. |
| **Tampering** — a later revision moves a restriction to another account, source or disposition holder | Identity (id, source, scope, holder) is fixed; any change is CONFLICT. A release by another holder is a CONFLICT, never a lift. |
| **Elevation** — a legal permit lifts an operator, fraud, AML or party-standing FULL block | `LedgerRestrictionPolicy`: REFUSED beats PERMIT_REQUIRED (stricter wins). |
| **Denial of service (fail-open vs fail-closed)** — terms not yet known | PENDING blocks only its own scope (non-legal: REFUSED; legal: permit required). Nothing outside an enrolled scope is affected, so no fleet-wide freeze (ADR-0395 D2). |
| **Information disclosure (tipping-off)** — an AML restriction shown to the customer | `TippingOffClass.RESTRICTED` is mandatory for AML (constructor rejects NONE). Consumers must not publish source or reason. |
| **Spoofing** — a PARTY scope silently ignored by a reader that cannot resolve parties | `covers()` never matches a party; the ledger endpoint rejects PARTY scope with 400 instead of acknowledging it. |

## Residual risk

- The generic `RevisionGuard` duplicates `LegalEffectRevisionGuard` (libs-legal, unmerged). Lift
  both into the platform kernel in one move.
- `instrument` scope, `sourceRef` and validity window (ADR-0397 D2) are not modelled yet.

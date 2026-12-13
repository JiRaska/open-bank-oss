---
date: 2026-12-13
decision-status: proposed
delivery-status: planned
authors: [OpenBank contributors]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [product-catalog, accounts, compliance]
summary: "The protected account becomes a banking-pack catalog product. Studio owns name, market, currency, fees and features; the jurisdiction pack owns statutory terms, shown read-only and enforced at draft and publish."
---

# ADR-0405 — Protected account is a catalog product whose statutory terms stay in the jurisdiction pack

## Context

ADR-0395 decided that CZ, SK and DE protected-funds law lives in versioned jurisdiction packs
(`openbank-libs/governance/legal-process/{CZ,SK,DE}.json`). ADR-0257, ADR-0258 and ADR-0345
decided that commercial products are catalog specifications, offerings and maker-checker
revisions whose schemas and approval policies are pack DATA, never kernel code. ADR-0341 made
the pinned published revision the single source of price and classification. None of them
decides who owns the parameters of the CZ protected account (o.s.r. s.304c). The gap is
measurable on `main`:

- `openbank-account-service/.../ProtectedAccountOpener.kt` opens the account under
  `openbank.protected-account.product-id`, a `@ConfigProperty` with no default that no gitops
  manifest sets (`git grep protected-account.product-id` finds only the class, its doc and an
  IT), so approval fails closed in every deployed environment.
- Currency is a constant, `PROTECTED_ACCOUNT_CURRENCY = "CZK"`, in two classes
  (`ProtectedAccountOpener.kt`, `ProtectedAccountService.kt`).
- No catalog schema, offering or seed describes it, so product studio cannot show it and nobody
  can see or change its fees, currency or market.

Two facts from the packs constrain the design and correct a premise worth stating:

- Only `CZ.json` carries a separate protected-account product. Its requirements include
  `protected-account-link`, `protected-account-establishment` (5 working days, typed deadline),
  `one-protected-account-per-debtor` (7-day court notice, prose only) and
  `protected-account-fees` ("no fee for establishment and maintenance", s.304c(1)).
- ADR-0395's own country table says SK must "not invent a Czech-style protected-account product"
  and DE is a P-Konto *conversion* of an existing account. So the programme is multi-country, but
  the separate product is CZ-only. A market qualifies by what its pack declares, never by a
  country list in code.

## Decision

We will model the protected account as an ordinary banking-pack catalog product and split its
parameters by owner.

1. **Schema.** `org.openbank.banking.protected-account` v1 joins `catalog-packs/banking`. Its
   attributes are the commercial and classification surface only: `currency`, `capability`
   (`legal.protected-account`, a const), `features` (debit card, overdraft, online banking),
   `accountingClass` and `regulatoryClass` (ADR-0341). Fees are ordinary revision price
   components (`role: FEE`).

2. **Catalog/studio-owned (maker-checker publish, as every product).** Offering code and name per
   market, currency, fees, features and market availability (`MarketContext.countries`).

3. **Pack-owned, read-only in studio.** The statutory terms: one-off unseizable amount rule and
   its parameters, establishment and other deadlines, one-per-debtor, notification duties and the
   fee restriction. Studio shows them per market with the pack's revision, state and manifest
   SHA-256, from `GET /api/v2/offerings/{id}/legal-terms`. The catalog bundles the pack JSON at
   build time from `openbank-libs/governance/legal-process` (the same derived-copy pattern
   agent-service uses for governance files), so there is one source and no hand copy.

4. **Binding is pack data, enforced by a kernel-neutral rule.** The banking `pack.json` entry for
   the schema declares `legalBinding`: the jurisdiction-pack requirement every market country must
   carry (`protected-account-link`) and price rules keyed to pack requirements
   (`protected-account-fees` forbids non-zero `FEE` components except cadence `USAGE`). The
   kernel interprets the binding generically (no pack vocabulary in kernel code, held by
   `catalog-kernel-neutrality`). A draft write or a publish is REJECTED (400, schema-violation
   shape) when a market country has no pack, its pack lacks the required requirement, or a price
   breaks a rule. A country whose pack drops the fee requirement stops constraining fees without a
   code change; a country whose pack never declares the product cannot list it.

5. **Seed.** A CZ offering (`CZ_PROTECTED_ACCOUNT`, CZK, no fees) is seeded as a DRAFT by the
   existing reference-offering seeder. Publishing stays a human checker step (ADR-0257
   maker-checker); seeding never makes a revision pinnable on its own.

6. **Resolution (slice 2).** account-service stops reading a configured product id and a
   currency constant. It asks the catalog for PUBLISHED offerings whose schema carries capability
   `legal.protected-account` and whose market includes the debtor's jurisdiction, takes the
   currency from the pinned revision, and fails closed when zero or more than one qualifies.
   Measured constraint for that slice: account opening today validates the product through the v1
   lookup (`ProductRevisionPinning`: `findById`, then
   `/api/v2/legacy-products/{productId}/published-revision`), and only deposit schemas are projected
   into v1 (`BankV1CompatibilityProjector`). A v2-only specification is therefore refused at
   opening. **Decided: opening takes a v2 offering pin.** The protected-account opener resolves
   the offering through the v2 catalog API and hands the opening use case a pin it already holds
   (offering, published revision, revision number, content hash), so the v1 lookup is not
   consulted for this product. The schema is NOT projected into the v1 compatibility layer: v1 is
   a compatibility surface for deposit products, and widening it to carry a statutory product
   would give a second, older read path the same authority as the revision itself. This follows
   ADR-0341 D1/D2 (the pinned revision is the single source of terms; billing, interest and
   account-service already read pinned revisions as `GET /api/v2/revisions/{id}`).

## Alternatives considered

- **Keep the config product id, set it in gitops.** Smallest change, and it unblocks approval.
  Rejected: the product stays invisible to studio, fees and currency stay unreviewable, and the
  "fee-free" property remains a comment instead of a control.
- **Copy the statutory terms into the schema or the revision.** Studio could edit everything in
  one place. Rejected: it creates a second, editable copy of law that ADR-0395 assigns to the
  pack, and a product owner could publish a 30-day establishment deadline.
- **Read the pack at runtime from libs-legal.** libs-legal today carries deadlines only, and
  `openbank-libs/docs/legal-effect-revisions.md` states the packs are design contracts, not an
  executable library. Bundling the JSON into the catalog image keeps the source single without
  inventing a runtime pack service ahead of ADR-0395's activation work.
- **Hard-code the fee-free check for CZ in the catalog.** Rejected by ADR-0257 and the
  `catalog-kernel-neutrality` gate: country and product vocabulary belongs in pack data.

## Consequences

**Positive**
- The product is visible and editable in studio; fees and currency go through maker-checker.
- A fee on the CZ product is refused at write and at publish, and the refusal cites the pack
  requirement, so the rule is visible where it bites.
- account-service loses a config value that was unset everywhere and a currency constant.

**Negative**
- Until a human publishes the seeded draft, slice 2 resolution finds zero products and keeps
  failing closed, which is the same deployed behaviour as today, now with a visible reason.
- The catalog's release axis now includes the pack JSON: a pack edit rebuilds the catalog.
- The fee rule interprets "maintenance" as periodic fees and leaves per-use (`USAGE`) fees
  unconstrained. That reading is a legal question (below), recorded in data so it can change
  without code.

**Neutral**
- SK and DE get no protected-account product; their packs do not declare the requirement, so the
  binding refuses those markets by construction.
- Gates: `catalog-kernel-neutrality` (enforced) keeps the rule out of kernel vocabulary;
  `legal-process-contracts` (enforced) keeps the pack JSON valid. No new gate: the binding is a
  single code path on every draft write and publish, covered by unit tests that fail when it is
  removed.

### Open legal questions (not decided here)

- Does s.304c(1) "no fee for establishment and maintenance" allow per-transaction fees on the
  protected account (cash withdrawal, card issuance)?
- Is an overdraft or a debit card on a protected account permitted? The pack is silent, so the
  features stay studio-owned until it says otherwise.
- Which re-designation or transfer deadlines beyond the typed 5-working-day establishment
  deadline apply? `protected-transfer-deadline` is still untyped in `CZ.json`, and the
  s.304c(4) 14-day re-designation (#18098) is not in the pack at all, so studio cannot show it
  until the pack carries it.

## Delivery check

- `git grep -n "openbank.protected-account.product-id" -- '*/src/main/**'` prints nothing
  (slice 2).
- `git grep -n 'PROTECTED_ACCOUNT_CURRENCY' -- '*/src/main/**'` prints nothing (slice 2).
- `ls openbank-product-catalog/src/main/resources/catalog-packs/banking/protected-account-v1.schema.json`
  exists and `pack.json` carries its `legalBinding` (slice 1).
- `./gradlew :openbank-product-catalog:test --tests '*LegalBinding*'` passes, and fails when the
  binding check in `GenericCatalogService` is removed (slice 1).

## Compliance impact

- PCI DSS: not applicable — no cardholder data is stored or processed by this change.
- DORA:    not applicable — no ICT third-party, incident or resilience control changes.
- GDPR:    not applicable — no new personal data; the catalog holds product terms only.
- PSD2:    not applicable — no payment-initiation or account-access surface changes.
- CNB:     the CZ protected account under o.s.r. s.304c; this ADR makes its fee restriction an
  enforced catalog rule and leaves the statutory terms with the ADR-0395 pack.

## References

- ADR-0257, ADR-0258, ADR-0341, ADR-0345 (catalog kernel, packs, pinned revisions, approval data)
- ADR-0380 (market admission; `MarketContext` countries)
- ADR-0395, ADR-0397 (jurisdiction packs, protected funds)
- `openbank-libs/governance/legal-process/CZ.json`

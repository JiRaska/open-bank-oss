---
date: 2026-12-02
decision-status: proposed
delivery-status: partial
followup: "none — market authoring parity and signed manifest-reference gates remain missing"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [architecture, compliance, product-catalog, ledger]
summary: "An offering is admitted on independent axes: licensed entity, host, operating model, distribution and partner programme. Each licensed entity, subsidiaries and SaaS clients included, runs its own deployment; ADR-0152 stands."
---

# ADR-0394 — Generic offering model: licensed entities, distribution arrangements and core-as-a-service

**Delivery audit (2026-12-08).** The generic offering model has substantial production and governance implementation. Two explicitly required parity/signature gates remain undelivered.

## Context

ADR-0380 decided how one Czech-licensed bank reaches other EU members through FOS or a
branch, and stated subsidiaries, third-party distribution and other licences as out of scope.
This ADR is needed because the platform must also serve (a) subsidiaries holding their own
licence, (b) partners distributing the bank's products under their own brand
(licence-as-a-service, "BaaS"), and (c) other regulated institutions running the platform for
their own licence (core-as-a-service, "SaaS"). Any country may use any operating model; SK/FOS
and AT/BRANCH remain reference scenarios only.

Adjacent decisions and why they do not already cover this:

| ADR | What it decides | Why it is not enough |
|---|---|---|
| ADR-0152 | One deployment serves exactly one regulated entity; no tenant dimension in schema, domain or OPA policy | Says what a deployment is, not how several entities are coordinated. This ADR keeps it. |
| ADR-0337 | A second legal entity's books are a separate ledger deployment | Applies the same rule to one non-bank entity; does not generalise it to licensed entities or SaaS clients |
| ADR-0380 | FOS/BRANCH admission, booking context, country packs, `openbank-libs-market` | Hard-wires two operating models and one bank (`host_country <> 'CZ'`, `mode IN ('FOS','BRANCH')` in catalogue `V17`); has no distribution axis |
| ADR-0174 | ICT third-party register and exit positions | Covers providers we consume, not the platform acting as ICT provider to a client institution |
| ADR-0284 | KYB onboarding of legal-entity customers | Customer-side entities, not partners or licensed providers |
| ADR-0367 | Return specs with entity/regime context | Reporting scope per entity; does not decide where an entity's data lives |

The two legal roles must not be conflated. In BaaS the licensed entity remains the regulated
provider and the customer's counterparty; the partner is a distributor or outsourced process
under that entity's oversight (EBA outsourcing guidelines; PSD2 Art. 19 agents; credit
intermediaries). In SaaS the client institution is the regulated provider, and we are its ICT
third-party service provider (DORA Art. 28–30). Using an agent or partner present in a host
state can turn FOS into an establishment; that classification is a legal input, not something
the software infers. Article references are the authors' reading and need legal confirmation
for each launch.

## Decision

### D1. Five independent axes; admission is their intersection

An offering is identified by `OfferingKey` = licensed entity × establishment × host country ×
operating model × distribution arrangement × programme × product × customer segment × channel.

| Axis | Values / owner |
|---|---|
| `LicensedEntityId` | A legal person with its own licence and home country: the home bank, a subsidiary bank, a SaaS client institution. Institutional registry. |
| Operating model | `HOME`, `FOS`, `BRANCH`. A subsidiary is not a mode: it is another licensed entity operating `HOME` in its own country. Reference data, not a `CHECK` enum. |
| `DistributionArrangement` | `DIRECT`, `TIED_AGENT`, `CREDIT_INTERMEDIARY`, `EMBEDDED_PARTNER`, `WHITE_LABEL`. Reference data. |
| `PartnerId`, `ProgrammeId` | A partner after due diligence, and one programme of it (products, hosts, brand, limits, fees, exit). Partner registry. Null means direct distribution, never "unknown". |
| Host, product, segment, channel | As ADR-0380. |

Admission permits a commitment only when all of these hold at once: the entity's licence or
passport scope; an active market grant for the exact key; the partner's contract, registrations
and risk rating; an active programme within its limits; verified customer facts; and a recorded
legal classification for that combination. A missing input refuses with a stable reason. The
ADR-0380 permit fence (single-use permit, consumption serialised with revocation) is reused
unchanged.

### D2. Pack layers may only narrow

Rules compose in six layers: platform invariants → EU and the entity's home country → host
country → operating-model overlay → distribution overlay → programme overlay. Only the host
layer may add obligations; a contradiction with the home/EU layer fails activation (ADR-0380 D3).
Layers 4–6 may only restrict. The evaluator in `openbank-libs-market` checks this monotonicity at
pack-set activation and rejects a violation, so readiness is composed from approved layers rather
than enumerated per cell. Every cell still needs its own grant approval (ADR-0380 D6).

### D3. One deployment per licensed entity; ADR-0152 stands

Each licensed entity — home bank, subsidiary, SaaS client — runs its own deployment of the same
images with its own databases, keys, OPA bundle and Keycloak realm, exactly as ADR-0152 and
ADR-0337 already prescribe. No `tenant_id` or entity column enters a domain schema. Within one
entity, establishment and book are accounting dimensions (ADR-0380 D5), not tenants.

A **group control plane** spans entities but holds no customer data: the institutional registry
(entities, establishments, licences, passports), the partner and programme registry, pack
registry and activation, and the fleet's GitOps provisioning of entity deployments. It talks to
entity deployments through versioned APIs and events only. Group reporting and consolidation
read each entity's frozen closes, the ADR-0337 read path.

### D4. Distribution is a dimension inside an entity, not a tenant

A programme belongs to exactly one licensed entity. `programmeId` is recorded on the contract
and on every posting's booking context at commitment; a later change is an evidenced transfer.
The customer belongs to the entity, not to the partner: ending a programme moves its customers to
direct servicing or another programme, or ends the contract under its terms. Partner access
uses its own OAuth client with an explicit partner principal type (never classified `HUMAN`),
and OPA scopes it to its own programme. This is authorisation scope, like a customer seeing only
their own accounts, not a tenant dimension under ADR-0152.

### D5. Regulated duties stay with the licensed entity

- AML/CFT: a partner may perform CDD as an outsourced process; its result is an evidenced claim
  that KYC accepts or rejects. Monitoring, sanctions screening and FIU reporting remain with the
  entity; programme risk rating tightens monitoring.
- Deposit protection: one depositor has one coverage limit per licensed entity across all
  programmes, FOS and branches. A partner brand must never suggest an additional limit, and
  every programme template names the entity holding the deposit.
- Books: fees, commissions and revenue share to partners are separate postings, never netted
  against customer balances. Reconciliation runs per book, currency and programme.
- Conduct and complaints: the entity approves partner communications and receives complaints.
- GDPR: the entity is controller; the partner's role (processor or joint controller) is a legal
  decision recorded on the programme.
- DORA: partner technology the entity depends on enters the ADR-0174 register. In SaaS, the
  platform operator meets the ICT-provider duties to each client entity: Art. 30 contract terms,
  audit rights, incident notification, data portability and exit. Per-entity deployments make
  exit a handover rather than a data extraction.

### D6. Fix the axes before more rows are written

Before ledger and lending adopt the booking context (ADR-0380 B2), extend `BookingContext` with
`programmeId`, replace the hard-coded home country and the `FOS`/`BRANCH` `CHECK` with
references to the entity's home and the operating-model reference data (new migrations; `V17`
is not edited), and add nullable `distributionArrangementId`/`programmeId` to grants, permits,
accounts, loans and the event envelope. Existing grants get the home bank and `DIRECT`, which is
provable because no other arrangement existed; other history follows ADR-0380 D7. The partner
service, partner API edge and SaaS provisioning are built with their first real partner or client,
not speculatively.

### D7. Market as Code: packs are signed, git-native artefacts on the ADR-0352 machinery

Country, operating-model, distribution and programme layers are authored as code, reusing the
ADR-0352 Product-as-Code mechanism instead of a second one:

- **Format.** Each layer is JSON under the ADR-0258 trusted profile (closed enums, local `$ref`,
  no scripts), with an immutable schema per `schemaVersion` and its `approvalPolicy` declared as
  data (ADR-0345).
- **Content module.** A new released component `openbank-markets` holds the public rules per
  layer, golden admission scenarios and property tests, so every rule change has a release and a
  changelog entry. Institution identifiers, notifications and partner contracts are never in it;
  they stay runtime evidence (ADR-0380) referenced opaquely.
- **Hash and signature.** Every artefact carries a `contentHash` with a named `hashProfile`, plus
  an `envelopeHash` over its envelope (identity, version, effective interval with explicit end
  semantics and zone, schema reference, legal sources, and the other canonical v1 metadata
  fields). Market packs use one new, fully specified profile `governed-rfc8785-v1`: RFC 8785 key ordering and RFC 8785 number
  serialisation, with money and rates as fixed-scale decimal strings. The existing
  `CanonicalJson` is not that profile, because it writes numbers differently from RFC 8785. The
  signature is over `envelopeHash`, produced with the publish-path key in OpenBao as in ADR-0352
  section 4. A grant's `pack_set_digest` is the `envelopeHash` of a signed market manifest;
  admission refuses an unsigned, unknown or mismatching one.
- **Market manifest as a bill of materials.** A market manifest contains no domain rules. It
  lists the signed hashes of the domain artefacts it relies on: product IR (ADR-0352), credit
  compliance pack (ADR-0212), financial-crime pack (ADR-0354), return specs (ADR-0367), KYB
  country pack (ADR-0284), tax rules. Activation verifies each reference is signed, active and in
  a compatible range. Retiring or replacing a referenced artefact marks every dependent market
  cell for review automatically.
- **Evaluation stays declarative.** Market layers are typed data, not behaviour. The admission
  evaluator in `openbank-libs-market` is a pure, total function of explicit time, facts and
  layers (D2). It does not need an IR interpreter; anything that computes money stays in the
  product IR.
- **Two approvals, neither alone activates.** An engineering PR to `openbank-markets` and the
  business roles from the layer's `approvalPolicy`, bound to the same hash, maker different from
  checker. Activation of a grant remains the separate, strong-auth step of ADR-0380 D6.
- **One CLI, three authoring surfaces, one artefact.** `obp` gains market sub-commands (`lint`,
  `compile`, `test`, `simulate`, `diff --behavioural` over a synthetic population showing which
  admissions flip, `explain`, `propose`). The CLI, the MCP tools and the admin-UI editor must
  produce byte-identical canonical JSON; the admin-UI editor opens the PR on the author's behalf.
  MCP exposes read and propose tools only; no sign, approve or activate tool exists.
- **Common envelope wraps, never rehashes.** The envelope (core: `artifactType`, `id`, `version`,
  `effectiveFrom`, `contentHash`, `hashProfile`, `payload`; optional: `effectiveUntil` with end
  semantics and zone, `schemaRef`, `signature`, `approval`, `approvalPolicy`, `legalSources`,
  `owner`, `lifecycleState`) lives in `openbank-libs-domain` and is adopted by market packs
  first. The existing v1 format also has a `dependencies` field, retained in canonical
  serialisation for signature and hash compatibility. New publications leave it empty.
  A measurement of `origin/main` on 2026-12-02 found 11 pack families with
  mutually incompatible canonical forms, four of whose hashes are already signed, pinned on
  contracts or part of an evidence chain (product IR, catalog revisions, credit compliance packs,
  financial-crime packs), plus fraud thresholds whose hash deliberately excludes the version and
  filed returns whose hash is attested. Therefore an existing family adopts the envelope with its
  own legacy `hashProfile` and the envelope only verifies that hash with that profile; no stored
  hash, signature or pin is ever recomputed. Each family's adoption is its own reviewed change, and
  a golden-hash gate per family must exist before it migrates.

Governed-artifact invariants. These bind every family that adopts the envelope. The verifier
named below is `GovernedArtifactVerifier` in `openbank-libs-domain` (introduced by #18048); refusal
codes marked *planned* do not exist yet.

1. **Legacy hash profiles are registered, never retired by rehashing.** Each legacy `hashProfile`
   name is recorded in a registry file, `openbank-libs/governance/pack-hash-families.yaml` (added by #18018),
   and an existing pack is only ever wrapped, never rehashed. Why: a rehash silently invalidates
   signatures, contract pins and evidence chains. Enforced by: the verifier, which refuses a
   profile absent from its supplied `HashProfileRegistry` with `governed.unknown_hash_profile`
   (#18048), and the repository registry check `.github/scripts/check-pack-hash-stability.py`
   (#18018), which fails when a registered family's golden hash changes.
2. **No overlapping versions of one pack.** The verifier refuses a set in which two versions of
   the same pack (`artifactType`, `id`) have overlapping effective intervals. An absent
   `effectiveUntil` counts as infinite. Compare the first instant outside the older interval
   (`exclusiveEnd`) with the start of the next. Equality allows adjacent versions. Why: an
   overlap makes admission depend on evaluation order. Enforced by: the verifier, refusal code
   `governed.pack_version_overlap`, raised by the set-level `GovernedArtifactVerifier.verifySet`.
3. **The IR revision version is in the envelope.** `approvalDigest` must bind the revision number,
   not the optimistic-lock version; that bug (#18049) is fixable independently and now, and does
   not wait on any migration. When product IR adopts the envelope, the envelope simply carries
   the revision version as a field. Why: an approval must name the content it approved, not a
   persistence counter. Enforced by: tests, a regression test in #18049 and an envelope-adoption
   test that the revision field equals the digest's revision number.
4. **New cross-artefact references live only in the payload.** New publications put every
   dependency in `payload`, covered by `contentHash`, and leave the v1 envelope’s `dependencies`
   empty. Why: one authoritative location binds dependencies to the payload hash used by other
   artefacts. A legacy v1 envelope’s metadata dependencies remain covered by `envelopeHash`
   and its signature; verification keeps the original hash for existing artefacts. Enforced
   at publication by the verifier (`GovernedArtifactVerifier.verifyNewPublication`), refusal code
   `governed.ref_outside_payload`; `verify` still accepts an existing signed v1 envelope unchanged.
5. **The base layer is its own signed artefact.** The platform and home-axes base layer is
   published as a separate signed artefact. Market manifests reference it by hash, and that
   reference lives inside `payload` (point 4); it is never embedded. Why: embedding copies the
   base into every market and lets the copies drift. Enforced by: the market-manifest payload
   schema (planned, #18070), which has no base-layer content fields and permits only a hash
   reference.
6. **`markets` is a data domain.** `markets` is in both `dataDomain` enums of
   `openbank-libs/governance/governance.schema.json` and in `domain-taxonomy.json`, and
   `openbank-markets` declares `dataDomain: markets`. `openbank-libs-market` carries no
   `governance.yaml` yet; it declares the same domain when it gains one. Why:
   market rules have their own owner, distinct from `products` or `compliance`. Enforced by: the
   governance schema validation, which rejects a `dataDomain` outside the enum.
7. **Golden hashes are pinned in both currencies.** A CZK golden is added alongside the existing
   goldens; no existing expected hash is ever changed, consistent with wrap-never-rehash. A
   `savings-czk-reference.json` product golden already exists under
   `openbank-products/src/main/resources/openbank-products/product-golden/`. Why: both currencies'
   rounding and scale must stay pinned. Enforced by: tests, the per-family golden-hash tests.

#### Delivery check

| Point | Command | Expected |
|---|---|---|
| 1 | `git ls-files openbank-libs/governance/pack-hash-families.yaml` | one path (after #18018) |
| 1 | `git grep -n "governed.unknown_hash_profile" -- openbank-libs-domain` | at least one hit (after #18048) |
| 2 | `git grep -n "governed.pack_version_overlap" -- openbank-libs-domain` | code present + negative verifier test refusing two versions of one pack id with overlapping intervals, including an open-ended `effectiveUntil`, plus the valid consecutive case (`GovernedArtifactTest`) |
| 4 | `git grep -n "governed.ref_outside_payload" -- openbank-libs-domain` | code present + negative verifier test refusing a new publication with a non-empty v1 `dependencies` field and a compatibility test preserving an existing signed v1 envelope (`GovernedArtifactTest`) |
| 5 | market-manifest payload schema validation (#18070) | schema declares no base-layer content fields; a negative fixture embedding base-layer content fails schema validation (planned) |
| 6 | `grep -c '"markets"' openbank-libs/governance/governance.schema.json` | `2` (both `dataDomain` enums) |
| 7 (manual review) | `git log --diff-filter=M --format=%h -- '*/pack-hash-golden/**' '*HashGoldenTest.kt'` (fixtures from #18018) | each modifying commit reviewed; an existing expected hash must never change |

Point 3 is checked by its tests rather than a grep.

## Alternatives considered

- **Shared multi-tenant deployment (`tenant_id`, Postgres RLS, keys per tenant).** Cheaper per
  entity and amortises infrastructure. Rejected: it reverses ADR-0152 and ADR-0337, puts a tenant
  filter on every money-path query, makes one RLS mistake a cross-institution data breach, blurs
  GDPR controllership and gives a DORA exit that is a data extraction instead of a handover.
- **Keep ADR-0380's two modes and model BaaS as product variants.** Smallest change. Rejected:
  partner, programme and legal classification would be encoded in product names, and the
  `FOS`/`BRANCH` constraint already blocks subsidiaries and SaaS.
- **A separate codebase or fork per subsidiary or SaaS client.** Full independence. Rejected:
  policy and security fixes would have to be repeated per fork, and no group view of partners and
  packs would exist.
- **Market packs authored and stored only in the catalogue database** (ADR-0380 as written: immutable
  manifests behind an admin API). Fewer moving parts. Rejected: no code review, no release history,
  no offline simulation, and a second hashing and approval mechanism next to ADR-0352.
- **Market packs as full ADR-0352 IR with an interpreter.** One format for everything. Rejected for
  now: market layers declare obligations and restrictions and compute no money; a total typed data
  model with a pure intersection evaluator is enough and smaller to assure.

## Consequences

**Positive:** any host country with any operating model and distribution arrangement, new
entities without schema change, legally distinct BaaS and SaaS roles, exit by handing over a
deployment, one reviewable and signed evidence model for products, financial crime, credit and markets.

**Negative:** each licensed entity costs a full deployment (databases, backups, close calendar);
a group control plane must be built and kept free of customer data; cross-entity views are
asynchronous; a rule change needs a PR and a release, so urgent legal changes rely on effective
dating prepared ahead and on grant suspension, which is a runtime operation.

**Neutral:** ADR-0152 is reaffirmed, not superseded. ADR-0380 stays in force; this ADR widens
its `MarketKey` and removes its subsidiary exclusion. Third-country (non-EU) entities and hosts
still need their own applicability decision.

**Enforcement.** Existing: gate `ledger-instance-switches-off` (ADR-0337, enforced) for
per-entity ledger deployments. Needed, as new checkers under `.github/scripts/`: (1) no
`tenant_id`/`legal_entity_id` column in any service migration (makes ADR-0152 checkable);
(2) no literal home country or `FOS`/`BRANCH` enum in a migration `CHECK` constraint;
(3) an admission conformance suite in `openbank-libs-market` test fixtures proving monotonic
layering and refusal on each missing input; (4) `market-pack-authoring-parity` and
`market-manifest-signed-references` and `pack-hash-stability` (golden hashes per family,
never recomputed), modelled on `product-ir-authoring-parity` and
`product-ir-determinism`. Each lands advisory, then enforced.

## Delivery check

- `git grep -nE "host_country <> 'CZ'|mode IN \('FOS', 'BRANCH'\)" -- '*/db/migration/*'`
  prints only the historical `V17` line, superseded by a later migration.
- `git grep -n "programmeId" openbank-libs-market/src/main` lists the field on `BookingContext`.
- `.github/gates/gates.yaml` contains the two migration checkers above with `mode: enforced`.
- `openbank-markets/version.txt` exists and the module is in `release-please-config.json`.
- `gates.yaml` contains `market-pack-authoring-parity` and `market-manifest-signed-references`.
- At decision time only the first printed the live constraint; the executable checks below measure the current gates.

```bash
git grep -n 'pack-hash-stability' -- .github/gates/gates.yaml  # existing pack-hash stability control
git grep -n -E 'id: (market-pack-authoring-parity|market-manifest-signed-references)' -- .github/gates/gates.yaml  # required authoring-parity and signed-reference gates
```

## Compliance impact

- PCI DSS: no cardholder-data change; a card programme via a partner keeps the entity's PCI scope.
- DORA: Art. 28–30 apply in both directions (partner technology we rely on; the platform as ICT
  provider to SaaS clients). Per-entity deployments bound the blast radius and support exit.
- GDPR: the licensed entity is controller per deployment; partner roles are recorded per programme.
- PSD2: agents and distributors are registered and supervised by the entity; SCA and payment
  admission are unchanged by distribution.
- CNB: home-bank licence, passport and outsourcing notifications are recorded as evidence; a
  subsidiary or SaaS client answers to its own supervisor.
- CRD / DGSD / AML: CRD Art. 35–39 (modes), DGSD coverage per licensed entity, AML duties retained
  by the entity under outsourcing. Legal confirms the applicable national implementation per launch.

## References

- ADR-0152, ADR-0174, ADR-0212, ADR-0258, ADR-0284, ADR-0337, ADR-0345, ADR-0352, ADR-0354, ADR-0367, ADR-0380
- `docs/strategy/eu-passporting-implementation-plan.md`
- `openbank-product-catalog/src/main/resources/db/migration/V17__passport_grant_permit_fence.sql`
- #16327

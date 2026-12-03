# Market readiness matrix — contract (admin-UI slice U3)

Status: **contract only**. Nothing here is implemented or wired into a service `openapi.yaml`.
Refs #16327. Sources: ADR-0380 D2, D3, D6 (accepted); ADR-0394 D1, D2, D6, D7 (proposed,
PR #17939); issues #17930 (pack manifest) and #17931 (grant lifecycle);
[`eu-passporting-implementation-plan.md`](eu-passporting-implementation-plan.md).

The matrix answers one question per offering cell: *may this cell take new business, and if not,
what is missing and who acts next?* It is a read model over the market-access registry
(ADR-0380 D2). It never grants, approves or activates anything, and it is not the admission
decision: admission (permit issue + consumption) remains the only authority for a commitment.

## 1. Cell model

### 1.1 Key

A cell is keyed by the ADR-0394 D1 `OfferingKey`:

| # | Axis | Field | Today on `main` (`passport_grants`) |
|---|---|---|---|
| 1 | Licensed entity | `licensedEntityId` (uuid) | `bank_id` |
| 2 | Establishment | `establishmentId` (uuid) | `establishment_id` |
| 3 | Host country | `hostCountry` (ISO 3166-1 alpha-2) | `host_country` (never `CZ` today) |
| 4 | Operating model | `operatingModel` (reference data: `HOME`, `FOS`, `BRANCH`) | `mode` (`FOS`/`BRANCH` only) |
| 5 | Distribution arrangement | `distributionArrangement` (reference data) | absent ⇒ `DIRECT` (ADR-0394 D6) |
| 6 | Programme | `programmeId` (uuid or `null` = direct, never "unknown") | absent ⇒ `null` |
| 7 | Product | `offeringId` (uuid) | `offering_id` |
| 8 | Customer segment | `customerSegment` | `customer_segment` |
| 9 | Channel | `channel` | `channel` |

Product is the **offering**, not a revision: revisions are pinned per contract and appear in a
cell's detail, not in its key.

### 1.2 Canonical `cellKey`

`cellKey` is an opaque, URL-safe string that clients must not parse; it is defined so that two
implementations produce the same key for the same cell:

1. Build the 9-element JSON array in the axis order above, every element a string or `null`
   (`programmeId` only). Strings are taken exactly as stored (uuids lower-case, country and
   enum values upper-case).
2. Canonicalise with RFC 8785 (`CanonicalJson`, the ADR-0394 D7 canonicaliser).
3. `cellKey = "mrc1." + base64url_nopad(canonical bytes)`.

The `mrc1` prefix versions the encoding; a new axis means `mrc2` and old keys keep resolving
by mapping the added axis to its default (`DIRECT`, `null`). The server returns `400` with
`code = CELL_KEY_INVALID` for a key that does not decode, does not round-trip, or has the wrong
arity. A hash would be shorter but not reversible; reversibility lets the detail endpoint answer
`NOT_ENABLED` for a cell that has no row without a lookup table.

### 1.3 State

`NOT_ENABLED | DRAFT | REVIEWED | READY | ACTIVE | SUSPENDED_FOR_NEW_BUSINESS | RETIRED`
(ADR-0380 D6, plus `NOT_ENABLED` for a missing cell).

State is **derived at `asOf`, never stored as a free field**. The derivation is a pure, total
function `cellState(inputs, asOf)` intended for `openbank-libs-market` so the matrix and
admission cannot disagree. Inputs:

- **G** — the grant for the exact key with the greatest effective interval covering `asOf`
  (renewal is a new grant id, so at most one may cover it; two overlapping is itself a finding,
  `GRANT_AMBIGUOUS`). Its lifecycle state from #17931.
- **L** — approvals of each pack layer in the composed set (ADR-0394 D2: platform → EU/home →
  host → operating model → distribution → programme), each bound to a layer hash.
- **M** — the market manifest referenced by `pack_set_digest`: signed, known, and every
  referenced artefact signed, active and in a compatible range (ADR-0394 D7; #17930).
- **E** — required evidence items with `validUntil` (ADR-0380 D6 "review expiry").
- **R** — review dates on the grant and on layers (`nextReviewDue`).

Evaluation, first match wins:

| Order | Condition | Derived state |
|---|---|---|
| 1 | no grant for the key, ever | `NOT_ENABLED` |
| 2 | grant revoked/retired, or its interval ended before `asOf` and no successor covers `asOf` | `RETIRED` |
| 3 | grant lifecycle is `SUSPENDED_FOR_NEW_BUSINESS` | `SUSPENDED_FOR_NEW_BUSINESS` |
| 4 | grant lifecycle is `ACTIVE` and M valid, all E unexpired, no R overdue, `asOf` within interval | `ACTIVE` |
| 5 | grant lifecycle is `ACTIVE` but rule 4 fails | `READY` with blockers (**effective downgrade**; see below) |
| 6 | lifecycle `READY` and L, M, E all satisfied | `READY` |
| 7 | lifecycle `READY` or `REVIEWED`, legal layer review recorded for all of L | `REVIEWED` |
| 8 | otherwise (lifecycle `DRAFT`, or a proposed grant) | `DRAFT` |

The derived state is never higher than the stored grant lifecycle and is lowered when an input
lapses. Two separate fields make that visible rather than silent:

- `lifecycleState` — the grant's recorded state (#17931), as stored;
- `state` — the derived state above; `state < lifecycleState` sets `degraded = true`.

Rule 5 must match admission: if admission refuses a cell, the matrix must not show `ACTIVE`.
Whether an expired evidence item on an `ACTIVE` grant blocks admission at once or only flags it
is open question Q1; the table assumes it blocks.

`NOT_ENABLED` is never inherited: a cell does not become enabled because a wider or sibling cell
is (ADR-0380 D6). ADR-0394 D2 composition reduces what has to be *reviewed* per cell, not the
need for a per-cell grant.

## 2. Missing list and next action

Each cell carries `missing[]`, empty only for `ACTIVE` without `degraded`:

| Field | Meaning |
|---|---|
| `kind` | `GRANT`, `LAYER`, `MANIFEST`, `ARTEFACT`, `EVIDENCE`, `REVIEW`, `APPROVAL` |
| `ref` | Layer id + hash, manifest digest, artefact hash, evidence id, or grant id. Opaque references only; no institutional identifiers (ADR-0380 D2) |
| `ownerRole` | Accountable role (e.g. `LEGAL`, `COMPLIANCE`, `OPERATIONS`, `ENGINEERING`, `PRODUCT`); the person is resolved by the reader's own directory, not exposed here |
| `reasonCode` | Stable code, see below |
| `since` | When the item became missing (event time, not computation time) |
| `expiresAt` | For time-bound items, when it lapses or lapsed; else `null` |

Reason codes (provisional; to be unified with the grant read/simulate refusal codes once that
contract exists, Q2):

`GRANT_MISSING`, `GRANT_AMBIGUOUS`, `GRANT_NOT_APPROVED`, `GRANT_NOT_EFFECTIVE`,
`GRANT_SUSPENDED`, `GRANT_RETIRED`, `LAYER_NOT_APPROVED`, `LAYER_NOT_MONOTONIC`,
`MANIFEST_UNKNOWN`, `MANIFEST_UNSIGNED`, `MANIFEST_SCHEMA_UNSUPPORTED`,
`ARTEFACT_NOT_ACTIVE`, `ARTEFACT_INCOMPATIBLE`, `ARTEFACT_REPLACED`,
`EVIDENCE_MISSING`, `EVIDENCE_EXPIRED`, `REVIEW_OVERDUE`, `ACTIVATION_SIGNOFF_MISSING`,
`INPUT_UNAVAILABLE`.

`INPUT_UNAVAILABLE` is emitted when a source (registry, manifest store) cannot be read: the cell
is then shown at its last derivable lower state, never optimistically (fail-closed, ADR-0380 D2).

`nextAction` is derived from `state` and the first `missing` item, never authored:

| `state` | `nextAction.code` | Typical owner |
|---|---|---|
| `NOT_ENABLED` | `PROPOSE_GRANT` | `PRODUCT` |
| `DRAFT` | `REVIEW_APPLICABILITY` | `LEGAL` |
| `REVIEWED` | `COMPLETE_TECHNICAL_EVIDENCE` | `ENGINEERING` |
| `READY` | `ACTIVATE` (strong auth, distinct people) or the first blocker if `degraded` | `COMPLIANCE`/`OPERATIONS` |
| `ACTIVE` | `NONE`, or `RENEW_EVIDENCE` / `REVIEW` when an item expires within the warning window | item owner |
| `SUSPENDED_FOR_NEW_BUSINESS` | `RESOLVE_SUSPENSION` or `RETIRE` | `COMPLIANCE` |
| `RETIRED` | `NONE` | — |

`nextAction` names *what*, not a link to a write endpoint: the matrix is read-only, and the
action is taken through the existing approval surfaces.

## 3. API fragment

Not wired into any spec. Conventions follow the product-catalog spec: `/api/v2`, `bearerAuth`,
`ApiError` (`traceId`, `status`, `code`, `message`, `timestamp`), cursor pagination shaped like
`CatalogEventPage` (`items`, `nextCursor`), `limit` 1–500 default 100.

```yaml
paths:
  /api/v2/market-readiness:
    get:
      tags: [Market readiness]
      operationId: listMarketReadiness
      summary: Read-only market readiness cells, derived at asOf
      description: >-
        Returns only materialised cells (a grant, draft or manifest exists for the key). The full
        product of axes is never enumerated; a key absent from the result is NOT_ENABLED. Each axis
        filter accepts repeated values (OR within an axis, AND across axes).
      parameters:
        - { name: licensedEntityId, in: query, schema: { type: array, items: { type: string, format: uuid } } }
        - { name: establishmentId, in: query, schema: { type: array, items: { type: string, format: uuid } } }
        - { name: hostCountry, in: query, schema: { type: array, items: { type: string, pattern: '^[A-Z]{2}$' } } }
        - { name: operatingModel, in: query, schema: { type: array, items: { type: string } } }
        - { name: distributionArrangement, in: query, schema: { type: array, items: { type: string } } }
        - name: programmeId
          in: query
          description: A uuid, or the literal DIRECT for cells without a programme.
          schema: { type: array, items: { type: string } }
        - { name: offeringId, in: query, schema: { type: array, items: { type: string, format: uuid } } }
        - { name: customerSegment, in: query, schema: { type: array, items: { type: string } } }
        - { name: channel, in: query, schema: { type: array, items: { type: string } } }
        - { name: state, in: query, schema: { type: array, items: { $ref: '#/components/schemas/MarketCellState' } } }
        - { name: degraded, in: query, schema: { type: boolean } }
        - name: asOf
          in: query
          description: Evaluation instant; defaults to computedAt. Must not be in the future.
          schema: { type: string, format: date-time }
        - name: groupBy
          in: query
          description: >-
            Pivot axes, at most two. With groupBy the response carries groups with per-state counts
            over the filtered materialised cells; without it, a flat cell page.
          schema:
            type: array
            maxItems: 2
            items: { $ref: '#/components/schemas/MarketAxis' }
        - { name: after, in: query, schema: { type: string } }
        - { name: limit, in: query, schema: { type: integer, minimum: 1, maximum: 500, default: 100 } }
      responses:
        '200':
          description: Cells (or groups) ordered by cellKey; persist nextCursor only with the same filters and asOf
          content:
            application/json:
              schema: { $ref: '#/components/schemas/MarketReadinessPage' }
        '400': { $ref: '#/components/responses/BadRequest' }
        '401': { $ref: '#/components/responses/Unauthorized' }
        '403': { $ref: '#/components/responses/Forbidden' }
  /api/v2/market-readiness/cells/{cellKey}:
    get:
      tags: [Market readiness]
      operationId: getMarketReadinessCell
      summary: One cell with its missing list and next action; an unmaterialised key answers NOT_ENABLED
      parameters:
        - name: cellKey
          in: path
          required: true
          schema: { type: string, pattern: '^mrc1\.[A-Za-z0-9_-]+$', maxLength: 2048 }
        - { name: asOf, in: query, schema: { type: string, format: date-time } }
      responses:
        '200':
          description: Derived cell (never 404 for a well-formed key)
          content:
            application/json:
              schema: { $ref: '#/components/schemas/MarketReadinessCell' }
        '400': { $ref: '#/components/responses/BadRequest' }
        '401': { $ref: '#/components/responses/Unauthorized' }
        '403': { $ref: '#/components/responses/Forbidden' }
components:
  schemas:
    MarketAxis:
      type: string
      enum: [licensedEntityId, establishmentId, hostCountry, operatingModel,
        distributionArrangement, programmeId, offeringId, customerSegment, channel]
    MarketCellState:
      type: string
      enum: [NOT_ENABLED, DRAFT, REVIEWED, READY, ACTIVE, SUSPENDED_FOR_NEW_BUSINESS, RETIRED]
    MarketCellKeyParts:
      type: object
      additionalProperties: false
      required: [licensedEntityId, establishmentId, hostCountry, operatingModel,
        distributionArrangement, programmeId, offeringId, customerSegment, channel]
      properties:
        licensedEntityId: { type: string, format: uuid }
        establishmentId: { type: string, format: uuid }
        hostCountry: { type: string, pattern: '^[A-Z]{2}$' }
        operatingModel: { type: string }
        distributionArrangement: { type: string }
        programmeId: { type: [string, 'null'], format: uuid }
        offeringId: { type: string, format: uuid }
        customerSegment: { type: string }
        channel: { type: string }
    MarketMissingItem:
      type: object
      additionalProperties: false
      required: [kind, ref, ownerRole, reasonCode, since]
      properties:
        kind: { type: string, enum: [GRANT, LAYER, MANIFEST, ARTEFACT, EVIDENCE, REVIEW, APPROVAL] }
        ref: { type: string, maxLength: 240 }
        ownerRole: { type: string, maxLength: 64 }
        reasonCode: { type: string, maxLength: 64 }
        since: { type: string, format: date-time }
        expiresAt: { type: [string, 'null'], format: date-time }
    MarketNextAction:
      type: object
      additionalProperties: false
      required: [code]
      properties:
        code: { type: string, maxLength: 64 }
        ownerRole: { type: [string, 'null'] }
        dueAt: { type: [string, 'null'], format: date-time }
    MarketReadinessCell:
      type: object
      additionalProperties: false
      required: [cellKey, key, state, degraded, missing, nextAction, asOf, computedAt]
      properties:
        cellKey: { type: string }
        key: { $ref: '#/components/schemas/MarketCellKeyParts' }
        state: { $ref: '#/components/schemas/MarketCellState' }
        lifecycleState: { oneOf: [{ $ref: '#/components/schemas/MarketCellState' }, { type: 'null' }] }
        degraded: { type: boolean }
        grantId: { type: [string, 'null'], format: uuid }
        packSetDigest: { type: [string, 'null'], pattern: '^[a-f0-9]{64}$' }
        effectiveFrom: { type: [string, 'null'], format: date-time }
        effectiveUntil: { type: [string, 'null'], format: date-time }
        nextReviewDue: { type: [string, 'null'], format: date-time }
        missing: { type: array, items: { $ref: '#/components/schemas/MarketMissingItem' } }
        nextAction: { $ref: '#/components/schemas/MarketNextAction' }
        unavailableFields:
          description: Fields whose source does not exist yet in this deployment (see section 5).
          type: array
          items: { type: string }
        asOf: { type: string, format: date-time }
        computedAt: { type: string, format: date-time }
    MarketReadinessGroup:
      type: object
      additionalProperties: false
      required: [values, counts]
      properties:
        values: { type: object, additionalProperties: { type: [string, 'null'] } }
        counts:
          type: object
          additionalProperties: false
          properties:
            DRAFT: { type: integer }
            REVIEWED: { type: integer }
            READY: { type: integer }
            ACTIVE: { type: integer }
            SUSPENDED_FOR_NEW_BUSINESS: { type: integer }
            RETIRED: { type: integer }
            degraded: { type: integer }
    MarketReadinessPage:
      type: object
      additionalProperties: false
      required: [asOf, computedAt]
      properties:
        items: { type: array, items: { $ref: '#/components/schemas/MarketReadinessCell' } }
        groups: { type: array, items: { $ref: '#/components/schemas/MarketReadinessGroup' } }
        nextCursor: { type: [string, 'null'] }
        asOf: { type: string, format: date-time }
        computedAt: { type: string, format: date-time }
```

Notes:

- **Roles.** Read-only. Proposed OPA actions `market-readiness.read` for staff roles that already
  read passport grants (catalogue/compliance/legal operator roles). No machine principal and no
  customer or partner principal is granted it; a partner view, if ever, is a separate,
  programme-scoped endpoint (ADR-0394 D4). The action is a read, so it does not enter the
  matrix-write grant list.
- **`asOf` vs `computedAt`.** `asOf` is the instant the state is evaluated *for*; `computedAt`
  is when the server evaluated it. A historical `asOf` re-derives from retained grant/approval
  history; it does not replay since-deleted evidence. Counts in `groups` never include
  `NOT_ENABLED` (it is unbounded, section 4).
- **Default view** (no `state` filter) = every materialised cell, i.e. any activity: a grant in
  any lifecycle state, a draft, or a manifest naming the key.

## 4. Combinatorics and performance

The key space is the product of nine axes. With *E* entities, *B* establishments per entity,
*H* hosts, *M* models, *D* arrangements, *P* programmes (+1 for direct), *O* offerings, *S*
segments and *C* channels, there are `E·B·H·M·D·(P+1)·O·S·C` cells in principle. Even modest
values multiply into a space that is overwhelmingly `NOT_ENABLED` and meaningless to page
through, and segment/channel are free strings today, so the product is not even finite.

Therefore:

- Only **materialised** cells exist as rows: keys with a grant (any lifecycle state), a draft,
  or a manifest/pack reference. Their number is bounded by the grants actually proposed.
- `NOT_ENABLED` is computed on demand by the detail endpoint from a decoded `cellKey`, and is
  never listed or counted.
- The list is ordered by `cellKey` with an opaque cursor bound to filters and `asOf`;
  `groupBy` aggregates over the filtered materialised set server-side, so the UI never pulls all
  cells to pivot.
- Derivation per cell is O(layers + evidence) and pure; a projection may cache the inputs keyed
  by grant version and manifest digest, but `state` is recomputed per `asOf` because expiry is
  time-dependent. A cached state with no `asOf` would be stale by construction.
- A layer or artefact change (ADR-0394 D7 "marks every dependent cell for review") invalidates
  the cells referencing that hash; it is an index lookup by hash, not a scan of the key space.

## 5. Available on `main` today vs waiting

| Field / behaviour | Source on `main` | Waits for |
|---|---|---|
| Axes 1–4, 7–9 | `passport_grants` (V17) | — (operating model limited to `FOS`/`BRANCH`, host ≠ `CZ`) |
| `distributionArrangement`, `programmeId` | none; constant `DIRECT` / `null` | ADR-0394 D6 migration |
| `HOME` operating model, other entities | none | ADR-0394 D6 (reference data replaces the `CHECK`) |
| `lifecycleState` | proposed / approved / revoked only | #17931 |
| `state` | mappable subset: no grant → `NOT_ENABLED`; proposed → `DRAFT`; approved and effective → shown as `READY` with `ACTIVATION_SIGNOFF_MISSING`*; revoked or interval ended → `RETIRED` | #17931 for `REVIEWED`, `ACTIVE`, `SUSPENDED_FOR_NEW_BUSINESS` |
| `packSetDigest` | stored, opaque 64-hex | #17930 to mean anything (`MANIFEST_*` codes) |
| Layer approvals (L), artefact references | none | ADR-0394 D2/D7, #17930 |
| Evidence (E) | single `evidence_ref` string, no expiry | #17931 (activation evidence); expiry model Q3 |
| Review dates (R) | none | #17931 / ADR-0380 D6 |
| Read source | no `GET` on passport grants; `/api/v2/events` carries `PASSPORT_GRANT` snapshots | a grant read endpoint (Q2) |

\* Today an approved grant is what admission accepts. Whether slice A labels it `READY` (honest
about the missing D6 sign-off) or `ACTIVE` (matches admission's behaviour today) is Q4; the
contract's rule is that the matrix must not disagree with admission, so if admission accepts it,
slice A either shows `ACTIVE` with a `degraded` note or admission is changed first.

**Slice A** (matrix over today's grants only) therefore returns axes 1–4, 7–9, `grantId`,
`packSetDigest`, the effective interval, the mapped `state`, and lists
`distributionArrangement`, `programmeId`, `lifecycleState`, `nextReviewDue` and the layer-level
`missing` kinds in `unavailableFields`, so the UI renders "not yet tracked" instead of a false
"complete".

## 6. Open questions

- **Q1.** Does an expired evidence item or overdue review on an `ACTIVE` grant block admission
  immediately, or only after a grace period? The matrix must mirror whatever admission does.
- **Q2.** Grant read/simulate contract: no branch `feat/product-catalog-grant-read-simulate`
  exists on `origin` at the time of writing. Its refusal codes should become the single
  vocabulary; the codes in section 2 are provisional until then. Also decides whether the matrix
  reads the catalogue directly or a projection of `/api/v2/events`.
- **Q3.** Evidence model: per-item ids with `validUntil` and owner role, replacing the single
  `evidence_ref` string — owned by #17931 or a separate issue?
- **Q4.** Slice A labelling of today's approved grants (`READY` vs `ACTIVE`), see section 5.
- **Q5.** Should `customerSegment` and `channel` become reference data? As free strings they
  make filters and pivots unreliable (`retail` vs `RETAIL`) and leave the key space unbounded.
- **Q6.** Where does the matrix live once the group control plane exists (ADR-0394 D3)? Per
  entity deployment, with the group view aggregating, is the ADR-0152-consistent default.
- **Q7.** Warning window for `RENEW_EVIDENCE` / `REVIEW` next actions: fixed, per evidence kind,
  or declared in the layer's `approvalPolicy`?

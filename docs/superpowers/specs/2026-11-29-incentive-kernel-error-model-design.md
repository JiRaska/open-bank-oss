# ADR-0326 phase b: incentive-service typed error migration

## Approved scope and evidence

Implement the next per-service slice of accepted ADR-0326 and open issue #11610 in
`openbank-incentive-service`. This service is not listed in `rules.yaml: money_path_services` and
no open pull request touches its files at the time of branching.

A phase-c opt-in was considered first, as required by the issue. Read-only Prometheus queries at
2026-11-29T07:03Z found no current raw series. The 24-hour series API retained one historical
series for `domestic-payment`, a money-path service, with
`thrown=IllegalArgumentException`, `mapped=IllegalArgumentException`, and `status=400`; its value
was two. The seven-day increase was approximately two. No measured non-money-path service was
available to triage. Missing series are not zero, so this change does not enable generic-JDK mapper
demotion and does not alter an availability SLO.

The selected phase-b scope is exactly:

1. Add service-owned `INCENTIVE_NOT_FOUND` and `INCENTIVE_CONFLICT` catalogue entries.
2. Migrate `IncentiveNotFound` and `IncentiveConflict` to the kernel `NotFound` and `Conflict`
   hierarchy.
3. Preserve every established HTTP 404/409 status and every legacy `error` message while adding
   the typed RFC 9457 and `ApiError`-compatible response members.
4. Delete `IncentiveNotFoundMapper`, `IncentiveConflictMapper`, their now-unused `IncentiveError`
   DTO, and exactly their two rows in the service-local mapper baseline.
5. Document the actual error responses in incentive-service OpenAPI and classify the contract diff.
6. Regenerate the derived error-code reference and shared OpenAPI schema from their source.

`IncentiveValidation`, all generic JDK mappers, the demotion flag, other services, money-path
migration, global `require` replacement, phase-d removal, and closure of #11610 are excluded.

## Approaches considered

- **One complete service-local slice (selected).** Migrate both local mappers together because they
  share one DTO, one error source file, and one contract. This leaves no arbitrary half-migrated
  local file and needs one service release.
- **Not-found only.** A smaller diff, but it strands the sibling conflict mapper and requires a
  second review and release for no additional safety; both migrations use already-proven kernel
  paths.
- **Phase-c flip or a fleet sweep.** Rejected. The required non-money-path counter evidence is not
  present, and a multi-service sweep would mix unrelated public contracts and release units.

## Architecture and response compatibility

A domain `IncentiveErrorCode` enum implements `ErrorCode`. `INCENTIVE_NOT_FOUND` has category
`NOT_FOUND`; `INCENTIVE_CONFLICT` has category `CONFLICT`. Their stable titles describe the broad
incentive resource and current-state conflict respectively, because each existing exception is used
for offers, promo codes, and reservations rather than one resource alone.

`IncentiveNotFound(message)` extends `NotFound` with `clientMessage=message`,
`errorCode=INCENTIVE_NOT_FOUND`, and `legacyError=message`. `IncentiveConflict(message)` follows the
same pattern with `Conflict` and `INCENTIVE_CONFLICT`. Constructor call sites and domain-layer
framework independence remain unchanged.

The existing `DomainExceptionMapper` becomes the only mapper for these types. It emits HTTP 404 or
409, keeps the exact legacy `error` string, and adds `type`, `title`, `status`, `detail`, `instance`,
`code`, `correlationId`, `retryable`, `traceId`, `message`, and `timestamp`. No exception internal
detail is newly exposed: the previous public `error` and the compatible `message`/`detail` values
are the same caller-visible message the local mapper already returned.

The OpenAPI document gains an `IncentiveError` schema with required legacy `error` plus optional
typed members, attached to every documented business 404/409 response while preserving each route's
specific description. Independent review found that the missing-offer `GET /offers/{id}` branch
previously returned an empty 404, so its null branch uses the existing
`IncentiveNotFound("offer not found")` to make the declared envelope real. Its status is unchanged
and no previous body or message is removed. The document's `info.version` moves from 1.3.0 to 1.4.0
only if the repository classifier confirms the resulting additive MINOR change; any other
classification stops delivery for re-evaluation. The shared error-code schema and reference are
generated, never hand-edited.

## Testing and failure handling

Test-driven delivery starts with failing mapper-equivalence tests and real-HTTP assertions before
production migration:

- Unit tests invoke `DomainExceptionMapper` for both exception classes and assert status, legacy
  `error`, stable code/title/type, caller message, correlation/trace consistency, and retryability.
- Existing `IncentiveRestContractIT` journeys assert the legacy and typed members on real 404 and
  409 responses through Quarkus, including the missing-offer GET, proving mapper registration rather
  than only direct method calls.
- Existing Pact provider suites are replayed for their declared 404 status and successful payload
  contracts. The current error interaction has no response-body matcher, so the real-HTTP tests are
  authoritative for exact legacy `error` compatibility; additive fields do not require a pact
  fixture rewrite.
- Catalogue, mapper-ratchet, generated-artifact, YAML, API-contract, ktlint, detekt, coverage, clean
  service build, and Quarkus CDI checks run on the final HEAD. JUnit XML totals, including skipped
  tests, are inspected explicitly.

A removed legacy member, changed status/message, duplicate catalogue code, stale mapper baseline,
non-additive API diff, failing provider contract, or unexpected test skip blocks the pull request.

## Delivery and rollback

Work occurs on `feat/incentive-kernel-error-model` from current `origin/main`, with signed commits
and a PR containing `Refs #11610`. No `version.txt`, changelog, or application version is edited by
hand. Independent review is required before CI completion is reported. Auto-merge is not enabled
without separate explicit owner approval.

Rollback reverts the single service migration: it restores both exceptions, both local mappers, the
legacy-only schema, and their two baseline rows together. There is no database, event, configuration,
or live-cluster mutation to roll back.

## Assumptions

- The owner's explicit instruction to continue without stopping approves this concrete realization
  of the already accepted ADR; no additional design or spec review pause is introduced by automation.
- The historical domestic-payment counter is not evidence for incentive-service and cannot authorize
  any phase-c flip.
- Existing broad not-found/conflict exception semantics are contractual; splitting them into more
  granular resource codes would be a separate client-contract decision, not part of this migration.

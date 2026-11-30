# ADR-0326 phase b: tpp-registry-service typed error migration

## Approved scope and evidence

Implement the next per-service slice of accepted ADR-0326 and open issue #11610 in
`openbank-tpp-registry-service`. The service is not listed in `rules.yaml: money_path_services`.
The open-PR file inventory found no collision for the service, the two source baselines, or the
two generated catalogue artifacts when the branch was prepared.

The production call sites establish exactly two migratable local contracts:

- `getTpp` and `blacklistTpp` throw `TppNotFoundException("TPP <id> not found")`; its local mapper
  answers 404 with `error="NOT_FOUND"` and the same text in `message`.
- `registerTpp` throws `TppAlreadyExistsException("TPP <id> already registered")`; its local mapper
  answers 409 with `error="CONFLICT"` and the same text in `message`.

The selected phase-b scope is exactly:

1. Add service-owned `TPP_NOT_FOUND` and `TPP_ALREADY_EXISTS` catalogue entries.
2. Migrate those two exceptions to the kernel `NotFound` and `Conflict` hierarchy while retaining
   their constructors, packages, caller-visible messages, and `Throwable.message` behavior.
3. Preserve HTTP 404/409 and legacy `error`/`message` members while adding the typed RFC 9457 and
   `ApiError`-compatible response members.
4. Delete `TppNotFoundMapper` and `TppAlreadyExistsMapper` plus exactly their two mapper-baseline
   rows. Rename the remaining single-declaration file to `EbaSyncUnavailableMapper.kt`, satisfying
   detekt `MatchingDeclarationName`. Rename its detekt `MagicNumber` entry, remove the two migrated
   detekt entries, format the retained EBA response with ktlint, and remove its stale ktlint block;
   the EBA mapping behavior stays unchanged.
5. Document the actual business error responses without weakening the separate idempotency
   contracts, and classify the exact OpenAPI diff with the repository classifier.
6. Regenerate the derived error-code reference and shared OpenAPI schema from their source.

`ConsentNotFoundException`, `EbaSyncUnavailableException` and its 503 mapper, generic JDK mappers,
idempotency exceptions, the demotion flag, SLOs, other services, money-path migration, phase-c/d
work, and closure of #11610 are excluded.

## Approaches considered

- **One complete pair of business-error migrations (selected).** Both exceptions use the same
  established kernel path and one authored error document. Migrating them together avoids a second
  service release and leaves only the deliberately separate EBA mapper in the local file.
- **Not-found only.** A smaller diff, but it would strand the sibling conflict mapper and repeat
  the same review, catalogue, and release work without adding a compatibility safeguard.
- **Include EBA or enable phase-c demotion.** Rejected. EBA has a different 503 availability
  contract, and this service-only evidence does not authorize generic-JDK mapper demotion or an SLO
  change. A fleet sweep would also mix unrelated public contracts and release units.

## Architecture and response compatibility

A framework-free `domain.model.TppRegistryErrorCode` enum implements `ErrorCode`.
`TPP_NOT_FOUND` has category `NOT_FOUND` and title `The third party provider does not exist`.
`TPP_ALREADY_EXISTS` has category `CONFLICT` and title `The third party provider is already
registered`. The second code is deliberately specific to duplicate registration, the only throw
site of `TppAlreadyExistsException`.

`TppNotFoundException(msg)` extends `NotFound` with `clientMessage=msg`,
`errorCode=TPP_NOT_FOUND`, and `legacyError="NOT_FOUND"`. `TppAlreadyExistsException(msg)` follows
the same pattern with `Conflict`, `TPP_ALREADY_EXISTS`, and `legacyError="CONFLICT"`. The kernel
constructor falls back to `clientMessage` for `Throwable.message` when no internal detail is given,
so the existing service tests and logging behavior remain valid.

The shared `DomainExceptionMapper` becomes the only mapper for these two types. It emits the same
status and legacy members and adds `type`, `title`, `status`, `detail`, `instance`, `code`,
`correlationId`, `retryable=false`, `traceId`, `message`, and `timestamp`. The URN values are
`urn:openbank:error:tpp-not-found` and `urn:openbank:error:tpp-already-exists`. No internal detail,
stack trace, database information, or new caller data is exposed.

## OpenAPI contract

Add a local `TppRegistryError` schema with required legacy `error` and `message` members and the
optional typed members emitted by `ProblemDetail`. Attach it to the GET-by-id 404 and blacklist 404.

Registration 409 has two real causes: duplicate registration returns `ProblemDetail`, while
idempotency refusal returns `ApiError`. The initial `anyOf` representation was semantically valid
but the repository classifier rejected it as `response-body-type-changed` (`object` to `any`). The
final additive representation is therefore one `TppRegistrationConflict` object schema with five
common required `ApiError` members and a closed `code` enum covering `TPP_ALREADY_EXISTS`,
`IDEMPOTENCY_KEY_REUSED`, and `IDEMPOTENCY_REQUEST_IN_PROGRESS`. OpenAPI 3.1 `allOf` with
`if`/`then`/`else` requires the RFC 9457, correlation, retry, and legacy members only for duplicate
registration; business-only members are forbidden in the idempotency variant unless explicitly
null. Empty objects, unknown codes, and mixed non-null variants are invalid, while both real response
bodies remain valid and no overlapping `oneOf` is used. The blacklist 409 remains the existing
`IdempotencyConflict`; it must not acquire the duplicate-registration schema. The sync 409 remains
`IdempotencyRequestInProgress` unchanged.

The document version moves from 1.2.0 to 1.3.0 only if `check-api-contract.py` classifies the exact
result as additive MINOR. Any other classification stops delivery for re-evaluation. Update the
authored English and Czech API/architecture documentation to describe the same runtime behavior,
including the unchanged local EBA 503 mapper. Generated catalogue files are never hand-edited.

## Testing and failure handling

Test-driven delivery starts with failing real-HTTP assertions before production migration:

- Extend the existing booted Quarkus suite with a missing-TPP GET and blacklist request. Assert
  status 404, exact legacy `error="NOT_FOUND"`, exact dynamic message, every typed member,
  `retryable=false`, linked occurrence/correlation/trace identifiers, and a timestamp between
  instants captured immediately before and after the call. Exercise both default `application/json`
  and opt-in `application/problem+json` content negotiation. Pin `authz.enforce=false` only in this
  suite so the blacklist request reaches the business not-found path without an OPA sidecar; RBAC
  and production authorization configuration remain unchanged.
- Extend the existing duplicate-registration idempotency IT with the equivalent 409 assertions,
  including timestamp recency and linked identifiers. Assert the typed business code on both the
  initial failure and the retry so the reservation-release contract still proves it reaches the use
  case rather than becoming an idempotency refusal.
- Replace the two direct local-mapper unit tests with `DomainExceptionMapper` equivalence tests.
  Assert exact legacy and typed fields, URN occurrence correlation, `traceId=correlationId`,
  timestamp recency, and `retryable=false`; retain the unchanged EBA mapper test.
- Existing service tests continue to assert exact `Throwable.message` values for both exceptions.
  Existing Pact provider replay remains in the final service build; its current contract covers the
  authorization-check route rather than these two error bodies, so real HTTP tests are authoritative.
- Run catalogue, mapper-ratchet, generated-artifact, service-docs, YAML, API-contract, ktlint,
  detekt, coverage, clean service build, and Quarkus CDI checks on final HEAD. Inspect all JUnit XML
  totals, including skipped tests and the folder/broker Pact execution modes.

A removed legacy member, changed status/message, altered idempotency response, duplicate catalogue
code, stale mapper baseline, non-additive API diff, failing provider contract, or unexpected test
skip blocks the pull request.

## Delivery and rollback

Work occurs on `feat/tpp-registry-kernel-error-model` from current `origin/main`, with signed commits
and a PR containing `Refs #11610`. No `version.txt`, changelog, or application version is edited by
hand. Two independent review subagents are required before CI completion is reported. Auto-merge is
not enabled without separate explicit owner approval for this new PR.

Rollback reverts the single service migration: it restores both exception base classes, both local
mappers, the legacy-only business-error schemas, and their two baseline rows together. There is no
database, event, configuration, or live-cluster mutation to roll back.

## Assumptions

- The owner's explicit instruction to continue without stopping approves this concrete realization
  of the already accepted ADR and the written spec; no additional design/spec review pause is
  introduced by automation.
- The exact registration 409 representation may be refined only if the repository API classifier
  demonstrates that `anyOf` is not additive; any such refinement must preserve both real contracts
  and must not use an overlapping `oneOf`.
- Existing broad not-found and duplicate-registration semantics are contractual. Splitting them into
  more granular resource codes is a separate client-contract decision, not part of this migration.

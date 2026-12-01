# ADR-0326 phase b: communication-service compatible not-found/conflict migration

## Approved scope and evidence

Implement the next per-service slice of accepted ADR-0326 and open issue #11610 in
`openbank-communication-service`. The service is not listed in `rules.yaml: money_path_services`.
The open-PR file inventory found no collision for the service, the two source baselines, or the two
generated catalogue artifacts when `feat/communication-kernel-error-model` was created from
`origin/main` at `b5d33973221538c07b489180909728602b5d2c11`.

The production mapper and throw-site inventory establishes six contracts that the existing kernel
compatibility path can preserve without a shared-library change:

- `PersonaNotFoundException`: 404, legacy `error` equal to the exception message.
- `StyleVersionNotFoundException`: 404, legacy `error` equal to the exception message.
- `StyleVersionConflictException`: 409, legacy `error` equal to the exception message.
- `PlaybookVersionNotFoundException`: 404, legacy `error` equal to the exception message.
- `PlaybookVersionConflictException`: 409, legacy `error` equal to the exception message.
- `GoldenSetEntryNotFoundException`: 404, legacy `error` equal to the exception message.

The selected scope is exactly:

1. Add six communication-owned catalogue entries for those exceptions.
2. Migrate the six exception base classes to kernel `NotFound` or `Conflict`, retaining their public
   constructors, packages, call sites, exact client messages, and `Throwable.message` behavior.
3. Preserve HTTP 404/409 and the legacy `error` member while adding the typed RFC 9457 and
   `ApiError`-compatible response members.
4. Delete exactly their six local mappers and six mapper-baseline rows. Leave the four validation
   mapper declarations and their tests/behavior in place.
5. Document the actual migrated error responses in `openapi.yaml` and the authored service document;
   classify the exact OpenAPI diff with the repository classifier before changing `info.version`.
6. Regenerate the derived error-code reference and shared OpenAPI schema from their source.

`StyleVersionValidationException`, `StyleLintRejectedException`,
`PlaybookVersionValidationException`, and `GoldenSetEntryValidationException` are excluded from this
PR. Their legacy validation contracts require `ValidationFailure.legacyError` support and, for lint
rejections, compatibility with a string-valued `violations` array. Those are shared-library and
wire-contract decisions for a separate stacked slice, not a reason to remove a legacy member here.
Generic JDK mappers, REST `require` migration, demotion flags, SLOs, other services, money-path
migration, phase-c/d work, and closure of #11610 are also excluded.

## Approaches considered

- **Migrate the six compatible not-found/conflict contracts (selected).** This removes more than half
  of the service's mapper declarations using the already reviewed kernel path, while leaving no
  response member or status behind. It also keeps the service release independent of libs releases.
- **Migrate all ten mappers and extend validation compatibility in the same PR.** Rejected for this
  slice: it mixes a service migration with a shared-library API/wire change, including a second
  interpretation of `violations`, and makes the contract review and rollback needlessly broad.
- **Migrate one representative exception only.** Rejected: it would repeat catalogue, OpenAPI,
  integration-test, review, and release overhead while leaving five mechanically identical mappers.

## Architecture and response compatibility

A framework-free `domain.CommunicationErrorCode` enum implements `ErrorCode` and owns:

- `COMMUNICATION_PERSONA_NOT_FOUND` (`NOT_FOUND`, title `The communication persona does not exist`),
- `COMMUNICATION_STYLE_VERSION_NOT_FOUND` (`NOT_FOUND`, title `The style version does not exist`),
- `COMMUNICATION_STYLE_VERSION_CONFLICT` (`CONFLICT`, title `The style version conflicts with its current state`),
- `COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND` (`NOT_FOUND`, title `The playbook version does not exist`),
- `COMMUNICATION_PLAYBOOK_VERSION_CONFLICT` (`CONFLICT`, title `The playbook version conflicts with its current state`),
- `COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND` (`NOT_FOUND`, title `The golden-set entry does not exist`).

Every exception passes the incoming constructor message as both `clientMessage` and `legacyError`.
The kernel constructor consequently preserves the previous `Throwable.message` when no separate
internal detail is supplied. No throw site or resource needs to change.

The shared `DomainExceptionMapper` becomes the only mapper for these six types. It emits the same
status and exact legacy `error` text, adds the catalogue `code`, RFC 9457 members, linked
correlation/trace identifiers, `retryable=false`, `message=detail`, and a current timestamp. The
corresponding URN is derived from each code. No internal detail, stack trace, persistence error, or
rejected value is added to a response.

## OpenAPI and authored documentation

Introduce local response schemas for the migrated bodies, with required legacy `error`, `status`,
`code`, `detail`, and `message` members and the other emitted typed members described consistently.
Attach them only to operations that can actually throw the six exceptions. Where one 404 has two
real causes (unknown persona versus an unpublished style/playbook), the schema's closed `code` enum
contains exactly the possible codes rather than claiming one cause or admitting arbitrary strings.
Existing 400 validation responses, including lint's string-valued `violations`, remain unchanged.

The committed contract currently has `info.version: 2.0.0`. Run the repository API-contract
classifier on the exact before/after documents. A MINOR move to 2.1.0 is permitted only for an
additive result; any breaking classification stops delivery for redesign. Update the authored
`docs/README.md` with the stable codes, preserved legacy member, and problem-media-type negotiation
rule. Generated catalogue artifacts are never hand-edited.

## Testing and failure handling

Test-driven delivery starts with failing mapper-equivalence and real-HTTP assertions before the
production migration:

- Add direct `DomainExceptionMapper` equivalence coverage for all six exceptions. Assert exact
  status, legacy `error`, caller message, stable code/title/URN, `retryable=false`, linked
  occurrence/correlation/trace identifiers, and timestamp recency.
- Strengthen the existing style, playbook, and golden-set real-PostgreSQL HTTP suites. Cover an
  unknown persona, missing style/playbook/golden-set IDs, and style/playbook conflicts. Assert the
  exact legacy and typed fields, not just the status. Exercise default `application/json` and the
  supported `Accept: application/problem+json, application/json` negotiation without changing the
  default content type.
- Keep the four validation mapper behaviors unchanged and retain their existing application and HTTP
  tests. Existing Pact folder and conditional broker provider verification remain in the final
  service build; the published-style 404 consumer contract remains authoritative for compatibility.
- Run catalogue, mapper-ratchet, generated-artifact, service-docs, duplicate-YAML, API-contract,
  ktlint, detekt, coverage, clean service build, and Quarkus CDI checks on final HEAD. Inspect JUnit
  XML totals, including skipped tests and both Pact execution modes.

A removed legacy member, changed status/message, altered validation body, duplicate catalogue code,
stale mapper baseline, non-additive API diff, failing provider contract, or unexpected test skip
blocks the pull request.

## Delivery and rollback

Work occurs on `feat/communication-kernel-error-model` with signed commits and a PR containing
`Refs #11610`. No `version.txt`, changelog, or application version is edited by hand. Two independent
review subagents are required before CI completion is reported. Auto-merge is not enabled without
separate explicit owner approval for this new PR.

Rollback reverts this single service migration: it restores the six exception base classes, six local
mappers, legacy-only response schemas, and six baseline rows together. There is no database, event,
configuration, or live-cluster mutation to roll back.

## Assumptions

- The owner's standing instruction to continue the accepted ADR-0326 program without stopping, and
  the explicit `pokracuj` after the preceding merged slice, approve this concrete realization and the
  written spec; no additional design/spec review pause is introduced by automation.
- Splitting the four validation contracts into a following shared-compatibility slice is a safety
  boundary, not a claim that the service or issue is complete after this PR.
- Existing broad not-found and conflict semantics are contractual. More granular reason codes are a
  separate client-contract decision, not part of this migration.

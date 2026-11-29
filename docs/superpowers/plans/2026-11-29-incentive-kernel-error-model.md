# Incentive Kernel Error Model Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Migrate incentive-service's two legacy 404/409 mappers to ADR-0326 typed errors without removing an established status or legacy `error` message.

**Architecture:** Service-owned catalogue codes feed the existing kernel `NotFound`/`Conflict` hierarchy and `DomainExceptionMapper`. The optional `legacyError` member preserves the old body while the same response gains RFC 9457 and `ApiError`-compatible members; the shrink-only mapper baseline and generated catalogue change in the same review unit.

**Tech Stack:** Kotlin, Quarkus, Jakarta REST, libs-domain/libs-runtime, RestAssured, JUnit 5, AssertJ, OpenAPI 3.0.3, Python catalogue generators.

## Global Constraints

- Scope is only `IncentiveNotFound` and `IncentiveConflict`; `IncentiveValidation`, generic JDK demotion, SLOs, other services, and phases c/d stay unchanged.
- Preserve every existing 404/409 status and exact legacy `error` message. Added typed members are additive.
- Stable codes are exactly `INCENTIVE_NOT_FOUND` (`NOT_FOUND`) and `INCENTIVE_CONFLICT` (`CONFLICT`).
- Stable titles are exactly `The incentive resource does not exist` and `The incentive request conflicts with the current state`.
- Delete exactly two mapper-baseline rows. Never hand-edit generated `docs/reference/error-codes.md` or `openbank-libs/governance/error-model.openapi.yaml`.
- OpenAPI starts at 1.3.0; use 1.4.0 only after the repository classifier confirms additive MINOR.
- Do not edit `version.txt`, `CHANGELOG.md`, or `quarkus.application.version`.
- All commits use `git commit -s -S`; the PR says `Refs #11610`, never `Closes #11610`.
- Execute inline in this session; reserve subagents for the owner's requested independent review.

---

### Task 1: Prove and implement typed exception compatibility

**Files:**
- Create: `openbank-incentive-service/src/test/kotlin/com/openbank/incentive/infrastructure/rest/IncentiveExceptionMapperEquivalenceTest.kt`
- Create: `openbank-incentive-service/src/main/kotlin/com/openbank/incentive/domain/IncentiveErrorCode.kt`
- Modify: `openbank-incentive-service/src/test/kotlin/com/openbank/incentive/integration/IncentiveRestContractIT.kt`
- Modify: `openbank-incentive-service/src/main/kotlin/com/openbank/incentive/domain/IncentiveErrors.kt`
- Delete: `openbank-incentive-service/src/main/kotlin/com/openbank/incentive/infrastructure/rest/IncentiveExceptionMappers.kt`
- Modify: `.github/scripts/service-local-exception-mappers-baseline.txt`
- Modify: `.github/scripts/error-code-catalogue-baseline.tsv`
- Generate: `docs/reference/error-codes.md`
- Generate: `openbank-libs/governance/error-model.openapi.yaml`

**Interfaces:**
- Consumes: `NotFound(clientMessage, errorCode, legacyError)`, `Conflict(clientMessage, errorCode, legacyError)`, and `DomainExceptionMapper.toResponse`.
- Produces: `IncentiveErrorCode.INCENTIVE_NOT_FOUND`, `IncentiveErrorCode.INCENTIVE_CONFLICT`, and domain exceptions mapped entirely by libs-runtime.

- [ ] **Step 1: Add failing real-HTTP compatibility assertions**

Add `import org.hamcrest.Matchers.notNullValue` to `IncentiveRestContractIT.kt`. Extend the first premature-publish response with:

```kotlin
Given { contentType("application/json") }
    .When { post("/api/v1/incentives/offers/$offerId/publish") }
    .Then {
        statusCode(409)
        body("error", equalTo("offer is not pending approval"))
        body("code", equalTo("INCENTIVE_CONFLICT"))
        body("type", equalTo("urn:openbank:error:incentive-conflict"))
        body("title", equalTo("The incentive request conflicts with the current state"))
        body("status", equalTo(409))
        body("detail", equalTo("offer is not pending approval"))
        body("message", equalTo("offer is not pending approval"))
        body("retryable", equalTo(false))
        body("instance", notNullValue())
        body("correlationId", notNullValue())
        body("traceId", notNullValue())
        body("timestamp", notNullValue())
    }
```

Extend the existing missing-offer customer reservation response with:

```kotlin
} Then {
    statusCode(404)
    body("error", equalTo("offer not found"))
    body("code", equalTo("INCENTIVE_NOT_FOUND"))
    body("type", equalTo("urn:openbank:error:incentive-not-found"))
    body("title", equalTo("The incentive resource does not exist"))
    body("status", equalTo(404))
    body("detail", equalTo("offer not found"))
    body("message", equalTo("offer not found"))
    body("retryable", equalTo(false))
    body("instance", notNullValue())
    body("correlationId", notNullValue())
    body("traceId", notNullValue())
    body("timestamp", notNullValue())
}
```

- [ ] **Step 2: Run the HTTP test and confirm the old body is red**

Run:

```bash
./gradlew :openbank-incentive-service:test --tests '*IncentiveRestContractIT'
```

Expected: FAIL on a missing typed member such as `code`; status and legacy `error` assertions remain valid. Do not treat a skipped class as a valid red or green result.

- [ ] **Step 3: Add direct mapper-equivalence tests**

Create `IncentiveExceptionMapperEquivalenceTest.kt`:

```kotlin
// SPDX-License-Identifier: Apache-2.0
package com.openbank.incentive.infrastructure.rest

import com.openbank.incentive.domain.IncentiveConflict
import com.openbank.incentive.domain.IncentiveNotFound
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class IncentiveExceptionMapperEquivalenceTest {
    @Test
    fun `not found preserves legacy error and adds the typed representation`() {
        val response = DomainExceptionMapper().toResponse(IncentiveNotFound("offer not found"))

        assertThat(response.status).isEqualTo(404)
        val problem = response.entity as ProblemDetail
        assertThat(problem.error).isEqualTo("offer not found")
        assertThat(problem.code).isEqualTo("INCENTIVE_NOT_FOUND")
        assertThat(problem.type).isEqualTo("urn:openbank:error:incentive-not-found")
        assertThat(problem.title).isEqualTo("The incentive resource does not exist")
        assertThat(problem.status).isEqualTo(404)
        assertThat(problem.detail).isEqualTo("offer not found")
        assertThat(problem.message).isEqualTo("offer not found")
        assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
        assertThat(problem.traceId).isEqualTo(problem.correlationId)
        assertThat(problem.retryable).isFalse()
    }

    @Test
    fun `conflict preserves legacy error and adds the typed representation`() {
        val response = DomainExceptionMapper().toResponse(IncentiveConflict("offer is not pending approval"))

        assertThat(response.status).isEqualTo(409)
        val problem = response.entity as ProblemDetail
        assertThat(problem.error).isEqualTo("offer is not pending approval")
        assertThat(problem.code).isEqualTo("INCENTIVE_CONFLICT")
        assertThat(problem.type).isEqualTo("urn:openbank:error:incentive-conflict")
        assertThat(problem.title).isEqualTo("The incentive request conflicts with the current state")
        assertThat(problem.status).isEqualTo(409)
        assertThat(problem.detail).isEqualTo("offer is not pending approval")
        assertThat(problem.message).isEqualTo("offer is not pending approval")
        assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
        assertThat(problem.traceId).isEqualTo(problem.correlationId)
        assertThat(problem.retryable).isFalse()
    }
}
```

Run `./gradlew :openbank-incentive-service:compileTestKotlin`. Expected before production edits: compilation failure because the two existing `RuntimeException` classes do not satisfy the mapper's `DomainException` input type.

- [ ] **Step 4: Add the minimal domain catalogue and hierarchy**

Create `IncentiveErrorCode.kt`:

```kotlin
// SPDX-License-Identifier: Apache-2.0
package com.openbank.incentive.domain

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** Incentive failures exposed through the shared typed error model (ADR-0326). */
enum class IncentiveErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    INCENTIVE_NOT_FOUND(ErrorCategory.NOT_FOUND, "The incentive resource does not exist"),
    INCENTIVE_CONFLICT(ErrorCategory.CONFLICT, "The incentive request conflicts with the current state"),
    ;

    override val code: String get() = name
}
```

Replace the first two declarations in `IncentiveErrors.kt`, leaving `IncentiveValidation` unchanged:

```kotlin
package com.openbank.incentive.domain

import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound

class IncentiveNotFound(message: String) :
    NotFound(
        clientMessage = message,
        errorCode = IncentiveErrorCode.INCENTIVE_NOT_FOUND,
        legacyError = message,
    )

class IncentiveConflict(message: String) :
    Conflict(
        clientMessage = message,
        errorCode = IncentiveErrorCode.INCENTIVE_CONFLICT,
        legacyError = message,
    )

class IncentiveValidation(message: String) : RuntimeException(message)
```

Delete `IncentiveExceptionMappers.kt`; its DTO has no remaining consumer.

- [ ] **Step 5: Shrink the mapper baseline and append catalogue rows**

Delete only these adjacent rows from `.github/scripts/service-local-exception-mappers-baseline.txt`:

```text
openbank-incentive-service	openbank-incentive-service/src/main/kotlin/com/openbank/incentive/infrastructure/rest/IncentiveExceptionMappers.kt	IncentiveConflictMapper
openbank-incentive-service	openbank-incentive-service/src/main/kotlin/com/openbank/incentive/infrastructure/rest/IncentiveExceptionMappers.kt	IncentiveNotFoundMapper
```

Insert these rows in code-sorted order in `.github/scripts/error-code-catalogue-baseline.tsv`, after `IDEMPOTENCY_REQUEST_IN_PROGRESS` and before `INTERNAL_ERROR`:

```text
INCENTIVE_CONFLICT	CONFLICT	false	The incentive request conflicts with the current state
INCENTIVE_NOT_FOUND	NOT_FOUND	false	The incentive resource does not exist
```

- [ ] **Step 6: Regenerate and verify the catalogue**

Run:

```bash
python3 .github/scripts/gen-error-code-catalogue.py
python3 .github/scripts/check-error-code-catalogue.py --root .
python3 .github/scripts/gen-error-code-catalogue.py --check
python3 .github/scripts/check-service-local-exception-mappers.py --root .
```

Expected: both new codes appear in generated outputs, all checks exit 0, and the mapper baseline contains no incentive rows.

- [ ] **Step 7: Run the focused tests and commit the working migration**

Run:

```bash
./gradlew :openbank-incentive-service:test --tests '*IncentiveExceptionMapperEquivalenceTest' --tests '*IncentiveRestContractIT'
```

Expected: PASS with both named classes present in JUnit XML, zero failures/errors, and zero skipped tests in those two classes.

Commit:

```bash
git add openbank-incentive-service .github/scripts docs/reference/error-codes.md openbank-libs/governance/error-model.openapi.yaml
git diff --cached --check
git commit -s -S -m "feat(incentive): migrate legacy errors to the kernel"
```

### Task 2: Publish the additive OpenAPI contract

**Files:**
- Modify: `openbank-incentive-service/src/main/resources/openapi.yaml`

**Interfaces:**
- Consumes: actual `ProblemDetail` JSON emitted in Task 1.
- Produces: `components.schemas.IncentiveError` and typed response content on all 19 documented business 404/409 responses.

- [ ] **Step 1: Attach the error schema without losing route-specific descriptions**

Transform each one-line 404/409 response into the following shape, preserving its existing description byte-for-byte. This complete script asserts the expected inventory of ten 404 and nine 409 responses:

```bash
python3 - <<'PY'
from pathlib import Path
import re

path = Path('openbank-incentive-service/src/main/resources/openapi.yaml')
text = path.read_text()
pattern = re.compile(r'^(?P<indent>        )"(?P<status>404|409)": \{description: (?P<description>[^}]+)\}$', re.M)

def expand(match):
    indent = match.group('indent')
    return (
        f'{indent}"{match.group("status")}":\n'
        f'{indent}  description: {match.group("description")}\n'
        f'{indent}  content:\n'
        f'{indent}    application/json:\n'
        f'{indent}      schema: {{$ref: \'#/components/schemas/IncentiveError\'}}'
    )

text, count = pattern.subn(expand, text)
assert count == 19, f'expected 19 incentive error responses, found {count}'
path.write_text(text)
PY
```

Add this schema immediately under `components.schemas`, before `CreateOffer`:

```yaml
    IncentiveError:
      type: object
      properties:
        error: {type: string}
        type: {type: string}
        title: {type: string}
        status: {type: integer, format: int32}
        detail: {type: string}
        instance: {type: string}
        code: {type: string, minLength: 1, maxLength: 64}
        correlationId: {type: string}
        retryable: {type: boolean}
        traceId: {type: string}
        message: {type: string}
        timestamp: {type: string, format: date-time}
      required: [error]
```

Add an ADR-0326 comment above `info.version` and change only that version from `1.3.0` to `1.4.0`:

```yaml
  # 1.3.0 -> 1.4.0 (ADR-0326 phase b): additive typed members on legacy 404/409 error bodies.
  version: 1.4.0
```

- [ ] **Step 2: Validate the contract and classify the exact diff**

Run from the worktree with its merge-base:

```bash
BASE=$(git merge-base HEAD origin/main)
python3 .github/scripts/check-openapi-route-conformance.py --service openbank-incentive-service --enforce
python3 .github/scripts/check-api-contract.py --base "$BASE" --enforce --oasdiff /Users/jiri.raska/Developer/open-bank-oss/.agent-work/gate-17518-tools/bin/oasdiff
```

Expected: route conformance exits 0 and the classifier accepts incentive-service 1.3.0 to 1.4.0 as additive MINOR.

- [ ] **Step 3: Replay contracts and commit OpenAPI**

Run:

```bash
./gradlew :openbank-incentive-service:test --tests '*IncentivePactFolderProviderVerificationTest' --tests '*IncentiveRestContractIT'
```

Expected: PASS; additive fields do not invalidate existing Pact interactions. Inspect the selected classes' XML and do not count a broker-gated skipped class as a successful replay.

Commit:

```bash
git add openbank-incentive-service/src/main/resources/openapi.yaml
git diff --cached --check
git commit -s -S -m "feat(incentive): document typed error responses"
```

### Task 3: Final verification, independent review, and pull request

**Files:**
- Modify only if verification finds a scoped defect: files from Tasks 1–2.
- Create outside tracked deliverables: `.agent-work/adr0326-incentive/` logs and PR body.

**Interfaces:**
- Consumes: the complete signed branch and its actual merge-base with current `origin/main`.
- Produces: verified diff, independent review findings resolved, real PR number, and fresh required-check results.

- [ ] **Step 1: Run the clean service gate**

Run:

```bash
./gradlew :openbank-incentive-service:build --rerun-tasks
./gradlew :openbank-incentive-service:ktlintCheck :openbank-incentive-service:detekt :openbank-incentive-service:quarkusBuild
```

Expected: both commands exit 0 and each named task actually appears. Parse every `TEST-*.xml`; report tests, failures, errors, and skipped separately. Do not clear the shared Gradle cache or kill another agent's daemon.

- [ ] **Step 2: Run governance and repository checks on final HEAD**

Run the catalogue/ratchet checks from Task 1 again, plus:

```bash
python3 .github/scripts/test_error_code_catalogue.py
python3 .github/scripts/test_gen_error_code_catalogue.py
python3 .github/scripts/test_service_local_exception_mappers.py
.github/scripts/check-duplicate-yaml-keys.sh
git diff --check origin/main...HEAD
git status --short
```

Expected: all applicable checks pass and the tracked worktree is clean. Run the complete gate manifest with the real PR number/body after opening the PR; record PASS/WARN/FAIL/UNFALSIFIED separately and never relabel an unfalsified or unrelated environmental failure as a pass.

- [ ] **Step 3: Obtain independent review and resolve findings**

Dispatch a read-only code-review subagent with the spec, plan, base SHA, and full diff. Request correctness, compatibility, catalogue/ratchet, API-contract, test-quality, security, and scope review. Fix every confirmed finding in this branch, rerun the affected checks, and have the reviewer verify the resolution.

- [ ] **Step 4: Push, open the PR, and wait for required CI**

Push `feat/incentive-kernel-error-model`, then create a PR from the repository template with `Refs #11610`. The summary must state the phase-c telemetry decision, two migrated exceptions, exact compatibility guarantees, OpenAPI MINOR, tests/skips, and the absence of any live-cluster or SLO mutation.

Run the full gate manifest using that real PR context and current merge-base. Resolve review/CI findings with new signed commits. Wait until every required check is green and verify the head SHA matches the checked local HEAD. Leave auto-merge disabled until the owner separately approves merging this PR.

## Independent-review correction

Both independent reviewers found that `IncentiveResource.getOffer` returned an empty 404 while the new OpenAPI response declared `IncentiveError`. The scoped correction modifies `IncentiveResource.kt` to throw the existing `IncentiveNotFound("offer not found")` on that null branch and adds a real-HTTP regression test in `IncentiveRestContractIT.kt`. The test failed before the production correction because the response had no content type or body; it must pass before delivery. HTTP status remains 404 and no previous response body is removed.

The reviewers also verified that the existing Pact error interaction declares only status 404, with no legacy `error` body matcher. The design therefore names the real-HTTP tests as authoritative for exact legacy-body compatibility; the Pact fixture remains unchanged. Repeat the affected HTTP/Pact tests, API classification, clean build, lint, detekt, coverage, CDI, and final-HEAD governance checks after this correction.

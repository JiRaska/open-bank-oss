# Communication Kernel Error Model Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Migrate six communication-service not-found/conflict exceptions to ADR-0326 typed errors without changing an established HTTP status, legacy `error`, caller message, or validation response.

**Architecture:** A framework-free `CommunicationErrorCode` enum feeds the existing kernel `NotFound`/`Conflict` hierarchy and shared `DomainExceptionMapper`. Passing each constructor message as both `clientMessage` and `legacyError` preserves the old body member and `Throwable.message`, while the shared mapper adds RFC 9457 and `ApiError`-compatible fields. Six local mappers and baseline rows disappear; four validation mappers remain untouched.

**Tech Stack:** Kotlin, Quarkus, Jakarta REST, libs-domain/libs-runtime, RestAssured, JUnit 5, AssertJ, real PostgreSQL integration tests, OpenAPI 3.0.3, oasdiff, Python catalogue generators.

## Global Constraints

- Scope is exactly `PersonaNotFoundException`, `StyleVersionNotFoundException`, `StyleVersionConflictException`, `PlaybookVersionNotFoundException`, `PlaybookVersionConflictException`, and `GoldenSetEntryNotFoundException`.
- Preserve every public constructor, package, throw site, HTTP 404/409 status, exact exception message, and legacy `error=<exception.message>` value.
- Stable codes/titles are exactly `COMMUNICATION_PERSONA_NOT_FOUND` / `The communication persona does not exist`, `COMMUNICATION_STYLE_VERSION_NOT_FOUND` / `The style version does not exist`, `COMMUNICATION_STYLE_VERSION_CONFLICT` / `The style version conflicts with its current state`, `COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND` / `The playbook version does not exist`, `COMMUNICATION_PLAYBOOK_VERSION_CONFLICT` / `The playbook version conflicts with its current state`, and `COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND` / `The golden-set entry does not exist`.
- All six use their matching `NOT_FOUND` or `CONFLICT` category and `retryable=false`.
- Leave `StyleVersionValidationException`, `StyleLintRejectedException`, `PlaybookVersionValidationException`, `GoldenSetEntryValidationException`, their local mappers, and all 400 bodies unchanged. Do not change libs-domain or libs-runtime.
- Keep default `application/json`; support `Accept: application/problem+json, application/json` without accepting problem-only `Accept` as a new route contract.
- Use the service's existing four-line AGPL-3.0-only header in every new or modified Kotlin file.
- Never hand-edit generated `docs/reference/error-codes.md` or `openbank-libs/governance/error-model.openapi.yaml`.
- OpenAPI starts at 2.0.0; use 2.1.0 only when the exact before/after diff is additive MINOR. Existing 400 responses and string-valued lint `violations` stay unchanged; use object/`allOf` schemas with closed per-response `code` enums, not `oneOf` or `anyOf`.
- Do not edit `version.txt`, `CHANGELOG.md`, or `quarkus.application.version`.
- All commits use `git commit -s -S`; the PR says `Refs #11610`, never `Closes #11610`.
- Execute inline in this session; reserve subagents for the owner's requested independent review. Do not enable auto-merge without separate explicit approval naming this new PR.

---

### Task 1: Prove and implement six typed exception contracts

**Files:**
- Create: `openbank-communication-service/src/test/kotlin/com/openbank/communication/integration/CommunicationErrorContractAssertions.kt`
- Modify: `openbank-communication-service/src/test/kotlin/com/openbank/communication/integration/CommunicationStyleRestContractIT.kt`
- Modify: `openbank-communication-service/src/test/kotlin/com/openbank/communication/integration/CommunicationPlaybookRestContractIT.kt`
- Modify: `openbank-communication-service/src/test/kotlin/com/openbank/communication/integration/CommunicationGoldenSetRestContractIT.kt`
- Create: `openbank-communication-service/src/test/kotlin/com/openbank/communication/infrastructure/rest/CommunicationExceptionMapperEquivalenceTest.kt`
- Create: `openbank-communication-service/src/main/kotlin/com/openbank/communication/domain/CommunicationErrorCode.kt`
- Modify: `openbank-communication-service/src/main/kotlin/com/openbank/communication/domain/CommunicationModels.kt:86-90`
- Modify: `openbank-communication-service/src/main/kotlin/com/openbank/communication/domain/PlaybookModels.kt:62-64`
- Modify: `openbank-communication-service/src/main/kotlin/com/openbank/communication/domain/GoldenSetModels.kt:39`
- Modify: `openbank-communication-service/src/main/kotlin/com/openbank/communication/infrastructure/rest/CommunicationExceptionMappers.kt`
- Modify: `.github/scripts/service-local-exception-mappers-baseline.txt:25-33`
- Modify: `.github/scripts/error-code-catalogue-baseline.tsv:6-7`
- Generate: `docs/reference/error-codes.md`
- Generate: `openbank-libs/governance/error-model.openapi.yaml`

**Interfaces:**
- Consumes: `NotFound(clientMessage, errorCode, legacyError)`, `Conflict(clientMessage, errorCode, legacyError)`, `DomainExceptionMapper.toResponse(DomainException)`, and `ProblemDetail` from existing libs modules.
- Produces: six `CommunicationErrorCode` values, six kernel domain exceptions, shared real-HTTP assertion helper `assertCommunicationError`, and no service-local mapper for the migrated types.

- [ ] **Step 1: Add the reusable real-HTTP assertion and failing integration coverage**

Create `CommunicationErrorContractAssertions.kt` with the AGPL header and:

```kotlin
package com.openbank.communication.integration

import io.restassured.response.ValidatableResponse
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.notNullValue
import java.time.Instant

internal data class ExpectedCommunicationError(
    val status: Int,
    val legacyError: String,
    val code: String,
    val type: String,
    val title: String,
    val contentType: String = "application/json",
)

internal fun assertCommunicationError(
    response: ValidatableResponse,
    expected: ExpectedCommunicationError,
    before: Instant,
    after: Instant,
) {
    response
        .statusCode(expected.status)
        .contentType(expected.contentType)
        .body("error", equalTo(expected.legacyError))
        .body("code", equalTo(expected.code))
        .body("type", equalTo(expected.type))
        .body("title", equalTo(expected.title))
        .body("status", equalTo(expected.status))
        .body("detail", equalTo(expected.legacyError))
        .body("message", equalTo(expected.legacyError))
        .body("retryable", equalTo(false))
        .body("instance", notNullValue())
        .body("correlationId", notNullValue())
        .body("traceId", notNullValue())
        .body("timestamp", notNullValue())
    val json = response.extract().body().jsonPath()
    val correlationId = json.getString("correlationId")
    assertThat(json.getString("instance")).isEqualTo("urn:openbank:error-occurrence:$correlationId")
    assertThat(json.getString("traceId")).isEqualTo(correlationId)
    assertThat(Instant.parse(json.getString("timestamp"))).isBetween(before, after)
}
```

In the three existing HTTP suites, capture `before = Instant.now()` immediately before and `after = Instant.now()` immediately after each measured request. Retain the response returned by `Then { ... }` and pass it to `assertCommunicationError`. Use these exact cases:

```kotlin
// CommunicationStyleRestContractIT: unknown-persona published GET; opt-in media negotiation.
ExpectedCommunicationError(
    status = 404,
    legacyError = "persona 'does-not-exist' not found",
    code = "COMMUNICATION_PERSONA_NOT_FOUND",
    type = "urn:openbank:error:communication-persona-not-found",
    title = "The communication persona does not exist",
    contentType = "application/problem+json",
)
// Request header: header("Accept", "application/problem+json, application/json").

// CommunicationStyleRestContractIT: self-publish 409.
ExpectedCommunicationError(
    status = 409,
    legacyError = "maker cannot publish their own style version",
    code = "COMMUNICATION_STYLE_VERSION_CONFLICT",
    type = "urn:openbank:error:communication-style-version-conflict",
    title = "The style version conflicts with its current state",
)

// CommunicationStyleRestContractIT: published GET after retire.
ExpectedCommunicationError(
    status = 404,
    legacyError = "persona 'contact-centre' has no published style version",
    code = "COMMUNICATION_STYLE_VERSION_NOT_FOUND",
    type = "urn:openbank:error:communication-style-version-not-found",
    title = "The style version does not exist",
)

// CommunicationPlaybookRestContractIT: self-publish 409.
ExpectedCommunicationError(
    status = 409,
    legacyError = "maker cannot publish their own playbook version",
    code = "COMMUNICATION_PLAYBOOK_VERSION_CONFLICT",
    type = "urn:openbank:error:communication-playbook-version-conflict",
    title = "The playbook version conflicts with its current state",
)

// CommunicationPlaybookRestContractIT: add a random-ID submit test.
val id = UUID.randomUUID()
ExpectedCommunicationError(
    status = 404,
    legacyError = "playbook version $id not found",
    code = "COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND",
    type = "urn:openbank:error:communication-playbook-version-not-found",
    title = "The playbook version does not exist",
)

// CommunicationPlaybookRestContractIT: add an unknown-persona draft test.
ExpectedCommunicationError(
    status = 404,
    legacyError = "persona 'no-such-persona' not found",
    code = "COMMUNICATION_PERSONA_NOT_FOUND",
    type = "urn:openbank:error:communication-persona-not-found",
    title = "The communication persona does not exist",
)

// CommunicationGoldenSetRestContractIT: unknown-persona create retains default JSON.
ExpectedCommunicationError(
    status = 404,
    legacyError = "persona 'no-such-persona' not found",
    code = "COMMUNICATION_PERSONA_NOT_FOUND",
    type = "urn:openbank:error:communication-persona-not-found",
    title = "The communication persona does not exist",
)

// CommunicationGoldenSetRestContractIT: add a random-ID delete test.
val id = UUID.randomUUID()
ExpectedCommunicationError(
    status = 404,
    legacyError = "golden-set entry $id not found",
    code = "COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND",
    type = "urn:openbank:error:communication-golden-set-entry-not-found",
    title = "The golden-set entry does not exist",
)
```

For the playbook unknown-persona draft, post `{"callScript":[]}` to `/api/v1/personas/no-such-persona/playbook-versions` as an editor. For the missing playbook submit, post to `/api/v1/personas/playbook-versions/$id/submit` as an editor. For the golden-set delete, call `/api/v1/personas/golden-set/$id` as an editor. Keep every pre-existing validation assertion unchanged.

- [ ] **Step 2: Prove the real-HTTP tests are red before production edits**

Run:

```bash
./gradlew :openbank-communication-service:test \
  --tests '*CommunicationStyleRestContractIT' \
  --tests '*CommunicationPlaybookRestContractIT' \
  --tests '*CommunicationGoldenSetRestContractIT'
```

Expected: FAIL on absent `code` while status and exact legacy `error` still hold. Read the three `TEST-*.xml` files and confirm each class executed with zero skipped tests; a skipped booted class is not red/green evidence.

- [ ] **Step 3: Add failing direct mapper-equivalence coverage for all six exceptions**

Create `CommunicationExceptionMapperEquivalenceTest.kt` with the AGPL header and:

```kotlin
package com.openbank.communication.infrastructure.rest

import com.openbank.communication.domain.GoldenSetEntryNotFoundException
import com.openbank.communication.domain.PersonaNotFoundException
import com.openbank.communication.domain.PlaybookVersionConflictException
import com.openbank.communication.domain.PlaybookVersionNotFoundException
import com.openbank.communication.domain.StyleVersionConflictException
import com.openbank.communication.domain.StyleVersionNotFoundException
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import com.openbank.libs.domain.error.DomainException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import java.time.Instant

class CommunicationExceptionMapperEquivalenceTest {
    private data class Case(
        val name: String,
        val exception: DomainException,
        val status: Int,
        val code: String,
        val type: String,
        val title: String,
        val message: String,
    )

    @TestFactory
    fun `legacy and typed representations agree`(): List<DynamicTest> = listOf(
        Case("persona", PersonaNotFoundException("persona 'p' not found"), 404,
            "COMMUNICATION_PERSONA_NOT_FOUND", "urn:openbank:error:communication-persona-not-found",
            "The communication persona does not exist", "persona 'p' not found"),
        Case("style missing", StyleVersionNotFoundException("style version s missing"), 404,
            "COMMUNICATION_STYLE_VERSION_NOT_FOUND", "urn:openbank:error:communication-style-version-not-found",
            "The style version does not exist", "style version s missing"),
        Case("style conflict", StyleVersionConflictException("style is stale"), 409,
            "COMMUNICATION_STYLE_VERSION_CONFLICT", "urn:openbank:error:communication-style-version-conflict",
            "The style version conflicts with its current state", "style is stale"),
        Case("playbook missing", PlaybookVersionNotFoundException("playbook version p missing"), 404,
            "COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND", "urn:openbank:error:communication-playbook-version-not-found",
            "The playbook version does not exist", "playbook version p missing"),
        Case("playbook conflict", PlaybookVersionConflictException("playbook is stale"), 409,
            "COMMUNICATION_PLAYBOOK_VERSION_CONFLICT", "urn:openbank:error:communication-playbook-version-conflict",
            "The playbook version conflicts with its current state", "playbook is stale"),
        Case("golden-set missing", GoldenSetEntryNotFoundException("golden-set entry g not found"), 404,
            "COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND", "urn:openbank:error:communication-golden-set-entry-not-found",
            "The golden-set entry does not exist", "golden-set entry g not found"),
    ).map { case ->
        dynamicTest(case.name) {
            val before = Instant.now()
            val response = DomainExceptionMapper().toResponse(case.exception)
            val after = Instant.now()
            assertThat(response.status).isEqualTo(case.status)
            val problem = response.entity as ProblemDetail
            assertThat(case.exception.message).isEqualTo(case.message)
            assertThat(problem.error).isEqualTo(case.message)
            assertThat(problem.code).isEqualTo(case.code)
            assertThat(problem.type).isEqualTo(case.type)
            assertThat(problem.title).isEqualTo(case.title)
            assertThat(problem.status).isEqualTo(case.status)
            assertThat(problem.detail).isEqualTo(case.message)
            assertThat(problem.message).isEqualTo(case.message)
            assertThat(problem.retryable).isFalse()
            assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
            assertThat(problem.traceId).isEqualTo(problem.correlationId)
            assertThat(problem.timestamp).isBetween(before, after)
        }
    }
}
```

Run `./gradlew :openbank-communication-service:compileTestKotlin`. Expected before production edits: compilation fails because the existing `RuntimeException` subclasses are not `DomainException` inputs.

- [ ] **Step 4: Add the minimal domain catalogue and migrate exception bases**

Create `CommunicationErrorCode.kt` with the AGPL header and:

```kotlin
package com.openbank.communication.domain

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** Communication failures exposed through the shared typed error model (ADR-0326). */
enum class CommunicationErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    COMMUNICATION_PERSONA_NOT_FOUND(ErrorCategory.NOT_FOUND, "The communication persona does not exist"),
    COMMUNICATION_STYLE_VERSION_NOT_FOUND(ErrorCategory.NOT_FOUND, "The style version does not exist"),
    COMMUNICATION_STYLE_VERSION_CONFLICT(ErrorCategory.CONFLICT, "The style version conflicts with its current state"),
    COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND(ErrorCategory.NOT_FOUND, "The playbook version does not exist"),
    COMMUNICATION_PLAYBOOK_VERSION_CONFLICT(ErrorCategory.CONFLICT, "The playbook version conflicts with its current state"),
    COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND(ErrorCategory.NOT_FOUND, "The golden-set entry does not exist"),
    ;

    override val code: String get() = name
}
```

Add `NotFound` and `Conflict` imports where needed and replace only the six declarations:

```kotlin
class PersonaNotFoundException(message: String) : NotFound(
    clientMessage = message,
    errorCode = CommunicationErrorCode.COMMUNICATION_PERSONA_NOT_FOUND,
    legacyError = message,
)

class StyleVersionNotFoundException(message: String) : NotFound(
    clientMessage = message,
    errorCode = CommunicationErrorCode.COMMUNICATION_STYLE_VERSION_NOT_FOUND,
    legacyError = message,
)

class StyleVersionConflictException(message: String) : Conflict(
    clientMessage = message,
    errorCode = CommunicationErrorCode.COMMUNICATION_STYLE_VERSION_CONFLICT,
    legacyError = message,
)

class PlaybookVersionNotFoundException(message: String) : NotFound(
    clientMessage = message,
    errorCode = CommunicationErrorCode.COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND,
    legacyError = message,
)

class PlaybookVersionConflictException(message: String) : Conflict(
    clientMessage = message,
    errorCode = CommunicationErrorCode.COMMUNICATION_PLAYBOOK_VERSION_CONFLICT,
    legacyError = message,
)

class GoldenSetEntryNotFoundException(message: String) : NotFound(
    clientMessage = message,
    errorCode = CommunicationErrorCode.COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND,
    legacyError = message,
)
```

Do not alter any throw site or validation declaration.

- [ ] **Step 5: Remove exactly six local mappers and shrink their baseline**

In `CommunicationExceptionMappers.kt`, remove imports and complete declarations for `PersonaNotFoundMapper`, `StyleVersionNotFoundMapper`, `StyleVersionConflictMapper`, `PlaybookVersionNotFoundMapper`, `PlaybookVersionConflictMapper`, and `GoldenSetEntryNotFoundMapper`. Retain the `status` helper and the complete validation/lint declarations. The remaining imports are exactly:

```kotlin
import com.openbank.communication.domain.GoldenSetEntryValidationException
import com.openbank.communication.domain.PlaybookVersionValidationException
import com.openbank.communication.domain.StyleLintRejectedException
import com.openbank.communication.domain.StyleVersionValidationException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
```

Delete exactly the six baseline rows naming those mapper classes. Do not remove rows for `StyleVersionValidationMapper`, `StyleLintRejectedMapper`, `PlaybookVersionValidationMapper`, or `GoldenSetEntryValidationMapper`.

Insert these six rows in sorted order between `BUSINESS_RULE_VIOLATION` and `CONFLICT` in `error-code-catalogue-baseline.tsv`:

```text
COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND	NOT_FOUND	false	The golden-set entry does not exist
COMMUNICATION_PERSONA_NOT_FOUND	NOT_FOUND	false	The communication persona does not exist
COMMUNICATION_PLAYBOOK_VERSION_CONFLICT	CONFLICT	false	The playbook version conflicts with its current state
COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND	NOT_FOUND	false	The playbook version does not exist
COMMUNICATION_STYLE_VERSION_CONFLICT	CONFLICT	false	The style version conflicts with its current state
COMMUNICATION_STYLE_VERSION_NOT_FOUND	NOT_FOUND	false	The style version does not exist
```

- [ ] **Step 6: Regenerate and verify derived error artifacts**

Run:

```bash
python3 .github/scripts/gen-error-code-catalogue.py
python3 .github/scripts/check-error-code-catalogue.py --root .
python3 .github/scripts/gen-error-code-catalogue.py --check
python3 .github/scripts/check-service-local-exception-mappers.py --root .
```

Expected: all commands exit 0; all six codes appear in generated outputs; exactly four communication mapper declarations and baseline rows remain.

- [ ] **Step 7: Run focused GREEN tests and commit the working migration**

Run:

```bash
./gradlew :openbank-communication-service:test \
  --tests '*CommunicationExceptionMapperEquivalenceTest' \
  --tests '*CommunicationStyleRestContractIT' \
  --tests '*CommunicationPlaybookRestContractIT' \
  --tests '*CommunicationGoldenSetRestContractIT'
```

Expected: PASS; all four named classes occur in JUnit XML with zero failures/errors/skips, six dynamic mapper cases execute, and both default and problem+json HTTP contracts execute.

Commit:

```bash
git add openbank-communication-service .github/scripts docs/reference/error-codes.md openbank-libs/governance/error-model.openapi.yaml
git diff --cached --check
git commit -s -S -m "feat(communication): migrate business errors to the kernel"
```

### Task 2: Publish the additive OpenAPI and authored documentation

**Files:**
- Modify: `openbank-communication-service/src/main/resources/openapi.yaml`
- Modify: `openbank-communication-service/src/main/resources/docs/README.md`

**Interfaces:**
- Consumes: actual `ProblemDetail` JSON and all six throw-site inventories from Task 1.
- Produces: typed error responses attached only to reachable operations, closed response-specific code vocabularies, additive contract version 2.1.0, and authored compatibility documentation.

- [ ] **Step 1: Add a common object schema, nine closed variants, and reusable responses**

Append this root `components` section to `openapi.yaml`. Each variant narrows the common object through `allOf`; no `oneOf`, `anyOf`, YAML alias, or open-ended response code is used. Both negotiated media types reference the identical variant schema.

```yaml
components:
  schemas:
    CommunicationProblemDetail:
      type: object
      required: [error, type, title, status, detail, instance, code, correlationId, retryable, traceId, message, timestamp]
      properties:
        error: {type: string, minLength: 1}
        type: {type: string, minLength: 1}
        title: {type: string, minLength: 1}
        status: {type: integer, format: int32}
        detail: {type: string, minLength: 1}
        instance: {type: string, minLength: 1}
        code: {type: string, minLength: 1, maxLength: 64}
        correlationId: {type: string, minLength: 1}
        retryable: {type: boolean}
        traceId: {type: string, minLength: 1}
        message: {type: string, minLength: 1}
        timestamp: {type: string, format: date-time}
    CommunicationPersonaNotFound:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [404]}
            code: {type: string, enum: [COMMUNICATION_PERSONA_NOT_FOUND]}
    CommunicationStyleNotFound:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [404]}
            code: {type: string, enum: [COMMUNICATION_STYLE_VERSION_NOT_FOUND]}
    CommunicationStylePublicationNotFound:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [404]}
            code: {type: string, enum: [COMMUNICATION_STYLE_VERSION_NOT_FOUND, COMMUNICATION_PERSONA_NOT_FOUND]}
    CommunicationStyleConflict:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [409]}
            code: {type: string, enum: [COMMUNICATION_STYLE_VERSION_CONFLICT]}
    CommunicationPublishedStyleNotFound:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [404]}
            code: {type: string, enum: [COMMUNICATION_PERSONA_NOT_FOUND, COMMUNICATION_STYLE_VERSION_NOT_FOUND]}
    CommunicationPlaybookNotFound:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [404]}
            code: {type: string, enum: [COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND]}
    CommunicationPlaybookConflict:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [409]}
            code: {type: string, enum: [COMMUNICATION_PLAYBOOK_VERSION_CONFLICT]}
    CommunicationPublishedPlaybookNotFound:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [404]}
            code: {type: string, enum: [COMMUNICATION_PERSONA_NOT_FOUND, COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND]}
    CommunicationGoldenSetEntryNotFound:
      allOf:
        - $ref: '#/components/schemas/CommunicationProblemDetail'
        - type: object
          properties:
            status: {type: integer, enum: [404]}
            code: {type: string, enum: [COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND]}
  responses:
    CommunicationPersonaNotFound:
      description: Unknown communication persona
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationPersonaNotFound'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationPersonaNotFound'}
    CommunicationStyleNotFound:
      description: Unknown style version
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationStyleNotFound'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationStyleNotFound'}
    CommunicationStylePublicationNotFound:
      description: Unknown style version, or its persona is missing after publication
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationStylePublicationNotFound'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationStylePublicationNotFound'}
    CommunicationStyleConflict:
      description: Style version conflicts with its current state or publication generation
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationStyleConflict'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationStyleConflict'}
    CommunicationPublishedStyleNotFound:
      description: Unknown persona or no published style version
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationPublishedStyleNotFound'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationPublishedStyleNotFound'}
    CommunicationPlaybookNotFound:
      description: Unknown playbook version
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationPlaybookNotFound'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationPlaybookNotFound'}
    CommunicationPlaybookConflict:
      description: Playbook version conflicts with its current state
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationPlaybookConflict'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationPlaybookConflict'}
    CommunicationPublishedPlaybookNotFound:
      description: Unknown persona or no published playbook version
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationPublishedPlaybookNotFound'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationPublishedPlaybookNotFound'}
    CommunicationGoldenSetEntryNotFound:
      description: Unknown golden-set entry
      content:
        application/json:
          schema: {$ref: '#/components/schemas/CommunicationGoldenSetEntryNotFound'}
        application/problem+json:
          schema: {$ref: '#/components/schemas/CommunicationGoldenSetEntryNotFound'}
```

The shared style-publish 404 includes persona-not-found because `CommunicationStyleService.publish` looks up the published version's persona after publication; playbook publish has no such lookup and must not claim that variant.

- [ ] **Step 2: Attach responses only to reachable routes**

Replace only the relevant response descriptions with `$ref` response components, preserving every existing success and 400 response:

```text
GET  /api/v2/personas/{personaKey}/editor-state 404 -> CommunicationPersonaNotFound
POST /api/v2/personas/{personaKey}/style-versions 404 -> CommunicationPersonaNotFound; 409 -> CommunicationStyleConflict
POST /api/v2/personas/style-versions/{id}/submit 404 -> CommunicationStyleNotFound; 409 -> CommunicationStyleConflict
POST /api/v2/personas/style-versions/{id}/publish 404 -> CommunicationStylePublicationNotFound; 409 -> CommunicationStyleConflict
POST /api/v2/personas/style-versions/{id}/retire 404 -> CommunicationStyleNotFound; 409 -> CommunicationStyleConflict
GET  /api/v1/personas/{personaKey}/published 404 -> CommunicationPublishedStyleNotFound
GET  /api/v2/personas/{personaKey}/published 404 -> CommunicationPublishedStyleNotFound
POST /api/v1/personas/{personaKey}/playbook-versions 404 -> CommunicationPersonaNotFound
POST /api/v1/personas/playbook-versions/{id}/submit 404 -> CommunicationPlaybookNotFound; 409 -> CommunicationPlaybookConflict
POST /api/v1/personas/playbook-versions/{id}/publish 404 -> CommunicationPlaybookNotFound; 409 -> CommunicationPlaybookConflict
POST /api/v1/personas/playbook-versions/{id}/retire 404 -> CommunicationPlaybookNotFound; 409 -> CommunicationPlaybookConflict
GET  /api/v1/personas/{personaKey}/playbook/published 404 -> CommunicationPublishedPlaybookNotFound
GET  /api/v1/personas/{personaKey}/playbook/search 404 -> CommunicationPersonaNotFound
POST /api/v1/personas/{personaKey}/golden-set 404 -> CommunicationPersonaNotFound
GET  /api/v1/personas/{personaKey}/golden-set 404 -> CommunicationPersonaNotFound
DELETE /api/v1/personas/golden-set/{id} 404 -> CommunicationGoldenSetEntryNotFound
```

Leave `/api/v1/communications/approvals/{id}` 404 unchanged because it is not one of the six migrated exceptions.

- [ ] **Step 3: Classify the exact contract diff and set only the API version**

Save the pre-change contract and classify the actual edited document before delivery:

```bash
mkdir -p .agent-work/adr0326-communication
git show HEAD:openbank-communication-service/src/main/resources/openapi.yaml \
  > .agent-work/adr0326-communication/openapi-before.yaml
cp openbank-communication-service/src/main/resources/openapi.yaml \
  .agent-work/adr0326-communication/openapi-after.yaml
/Users/jiri.raska/Developer/open-bank-oss/.agent-work/gate-17518-tools/bin/oasdiff \
  changelog .agent-work/adr0326-communication/openapi-before.yaml \
  .agent-work/adr0326-communication/openapi-after.yaml
```

Expected: only additive response/schema changes. Then set:

```yaml
  # 2.0.0 -> 2.1.0 (ADR-0326 phase b): additive typed error responses; existing members remain.
  version: 2.1.0
```

Run route conformance now and the repository classifier on the committed diff in Step 5. Any breaking/non-additive result stops delivery for redesign rather than forcing 2.1.0.

- [ ] **Step 4: Document the stable compatibility contract**

Append this section to `docs/README.md`:

```markdown
## Typed business errors

Six not-found/conflict exceptions use libs-runtime's `DomainExceptionMapper` (ADR-0326). Their bodies preserve the exact legacy `error` text and caller-safe message, with the same text in `message` and `detail`. They add `type`, `title`, `status`, `instance`, `code`, `correlationId`, `traceId`, `retryable=false`, and a current `timestamp`; `instance` is `urn:openbank:error-occurrence:<correlationId>` and `traceId` equals `correlationId`.

| Exception | HTTP | Stable `code` |
|---|---:|---|
| `PersonaNotFoundException` | 404 | `COMMUNICATION_PERSONA_NOT_FOUND` |
| `StyleVersionNotFoundException` | 404 | `COMMUNICATION_STYLE_VERSION_NOT_FOUND` |
| `StyleVersionConflictException` | 409 | `COMMUNICATION_STYLE_VERSION_CONFLICT` |
| `PlaybookVersionNotFoundException` | 404 | `COMMUNICATION_PLAYBOOK_VERSION_NOT_FOUND` |
| `PlaybookVersionConflictException` | 409 | `COMMUNICATION_PLAYBOOK_VERSION_CONFLICT` |
| `GoldenSetEntryNotFoundException` | 404 | `COMMUNICATION_GOLDEN_SET_ENTRY_NOT_FOUND` |

Responses remain `application/json` by default. A caller requesting `Accept: application/problem+json, application/json` receives the same document as `application/problem+json`; problem-only `Accept` is not a new endpoint media type. The four validation/lint mappers deliberately retain their existing 400 bodies, including lint's string-valued `violations`.
```

- [ ] **Step 5: Verify docs, commit the contract, and classify HEAD**

Run:

```bash
python3 .github/scripts/check-openapi-route-conformance.py \
  --service openbank-communication-service --enforce
./gradlew :openbank-communication-service:verifyServiceDocs
git add openbank-communication-service/src/main/resources
git diff --cached --check
git commit -s -S -m "feat(communication): document typed business errors"
BASE=$(git merge-base HEAD origin/main)
python3 .github/scripts/check-api-contract.py --base "$BASE" --enforce \
  --oasdiff /Users/jiri.raska/Developer/open-bank-oss/.agent-work/gate-17518-tools/bin/oasdiff
```

Expected: route/docs checks pass and the repository classifier accepts communication-service 2.0.0 to 2.1.0 as additive MINOR. Re-read current `origin/main` before the final PR to ensure no competing contract version landed.

### Task 3: Final verification, independent review, and pull request

**Files:**
- Modify only if verification finds a scoped defect: files from Tasks 1–2.
- Create outside tracked deliverables: `.agent-work/adr0326-communication/` logs and PR body.

**Interfaces:**
- Consumes: the complete signed branch, actual merge-base with current `origin/main`, and real PR metadata.
- Produces: verified diff, two independent reviews with findings resolved, real PR number, and fresh required-check/merge-train results.

- [ ] **Step 1: Run clean service and CDI gates**

Run:

```bash
./gradlew :openbank-communication-service:build --rerun-tasks
./gradlew :openbank-communication-service:ktlintCheck \
  :openbank-communication-service:detekt \
  :openbank-communication-service:koverVerify \
  :openbank-communication-service:quarkusBuild
```

Expected: both commands exit 0 and every named task actually appears in output. Parse every `TEST-*.xml` for tests/failures/errors/skipped. Identify `CommunicationPactFolderProviderVerificationTest` execution and broker-gated skips separately; do not call a green exit code proof that a skipped class ran. Do not clear the shared Gradle cache or kill another agent's daemon.

- [ ] **Step 2: Run governance and repository checks on final HEAD**

Run:

```bash
python3 .github/scripts/check-error-code-catalogue.py --root .
python3 .github/scripts/gen-error-code-catalogue.py --check
python3 .github/scripts/check-service-local-exception-mappers.py --root .
python3 .github/scripts/test_error_code_catalogue.py
python3 .github/scripts/test_gen_error_code_catalogue.py
python3 .github/scripts/test_service_local_exception_mappers.py
.github/scripts/check-duplicate-yaml-keys.sh
git diff --check origin/main...HEAD
git status --short
```

Expected: all applicable checks pass; no generated drift, stale baseline, duplicate YAML finding, whitespace error, or tracked worktree change remains. Any advisory output is inspected rather than inferred from exit code. No `version.txt`, changelog, or application-version diff exists.

- [ ] **Step 3: Obtain two independent reviews and resolve findings**

Dispatch two read-only review subagents against final HEAD with the spec, plan, base SHA, and full diff. Give one correctness/HTTP compatibility/OpenAPI focus and the other catalogue/ratchet/test-quality/security/scope focus. Fix every confirmed finding in this branch, rerun affected checks, and have the relevant reviewer verify resolution. Do not dispatch implementation or exploration subagents.

- [ ] **Step 4: Push, open the PR, and run the complete local gate manifest**

Fetch fresh `origin/main`, merge it into this branch if needed, re-run affected checks after any merge, and inspect open-PR file collisions. Push `feat/communication-kernel-error-model` and create a PR using a body file with `Refs #11610`. State the six exceptions, exact status/message/`error` preservation, unchanged validation/Pact contracts, OpenAPI classification, test totals/skips, and absence of live-cluster or SLO mutation.

With the real PR number:

```bash
PR_DIFF_BASE=$(git merge-base HEAD origin/main) BASE_REF=$(git merge-base HEAD origin/main) \
  GITHUB_REPOSITORY=JiRaska/open-bank-oss PR_NUMBER=<real-pr-number> \
  PR_BODY="$(gh pr view <real-pr-number> --json body -q .body)" \
  python3 .github/scripts/run-gates.py --all
```

Record PASS/WARN/FAIL/UNFALSIFIED separately and resolve every owned failure with a signed commit. Replace `<real-pr-number>` with the actual number in the executed command; never call an unfalsified gate a pass.

- [ ] **Step 5: Verify required CI and leave merge disabled until separately approved**

Wait until every required check and the repository merge train are green on the final remote HEAD, and verify that SHA equals local HEAD. Inspect actual job/step conclusions and service test totals, including Pact folder replay and broker skips. Verify `autoMergeRequest=null`. Do not merge or arm auto-merge without a new explicit owner approval naming this PR; after such approval use only the normal squash/auto-merge path, never `--admin` or priority labels.

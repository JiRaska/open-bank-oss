# TPP Registry Kernel Error Model Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Migrate tpp-registry-service's legacy business 404/409 mappers to ADR-0326 typed errors without changing an established status, legacy `error`, dynamic message, or idempotency contract.

**Architecture:** A framework-free service `ErrorCode` enum feeds the existing kernel `NotFound`/`Conflict` hierarchy and `DomainExceptionMapper`. `legacyError` retains the old wire members while the same body gains RFC 9457 and `ApiError`-compatible fields. The shrink-only mapper baseline, source catalogue baseline, generated catalogue, OpenAPI, and bilingual authored documentation change in one review unit.

**Tech Stack:** Kotlin, Quarkus, Jakarta REST, libs-domain/libs-runtime, RestAssured, JUnit 5, AssertJ, OpenAPI 3.1, oasdiff, Python catalogue generators.

## Global Constraints

- Scope is only `TppNotFoundException` and `TppAlreadyExistsException`; `ConsentNotFoundException`, EBA 503, idempotency errors, generic JDK demotion, SLOs, other services, and phases c/d stay unchanged.
- Preserve HTTP 404/409 and exact legacy values `error="NOT_FOUND"` / `error="CONFLICT"` plus `TPP <id> not found` / `TPP <id> already registered` in `message` and `detail`.
- Stable codes are exactly `TPP_NOT_FOUND` (`NOT_FOUND`) and `TPP_ALREADY_EXISTS` (`CONFLICT`).
- Stable titles are exactly `The third party provider does not exist` and `The third party provider is already registered`.
- Delete exactly the two migrated mapper-baseline rows; rename the remaining single-declaration file to `EbaSyncUnavailableMapper.kt`. Update its detekt path, remove the two migrated detekt entries, format the retained EBA response, and delete its stale ktlint block without changing EBA mapping behavior.
- Never hand-edit generated `docs/reference/error-codes.md` or `openbank-libs/governance/error-model.openapi.yaml`.
- Registration 409 uses the additive `TppRegistrationConflict` object with a closed `code` enum and OpenAPI 3.1 `allOf`/`if`/`then`/`else` constraints after the classifier rejected `anyOf`; no overlapping `oneOf`, and blacklist/sync idempotency responses remain distinct.
- OpenAPI starts at 1.2.0; use 1.3.0 only after the repository classifier confirms additive MINOR.
- Do not edit `version.txt`, `CHANGELOG.md`, or `quarkus.application.version`.
- All commits use `git commit -s -S`; the PR says `Refs #11610`, never `Closes #11610`.
- Execute inline in this session; reserve subagents for the owner's requested independent review.

---

### Task 1: Prove and implement typed exception compatibility

**Files:**
- Modify: `openbank-tpp-registry-service/src/test/kotlin/com/openbank/tppregistry/integration/TppRegistryBootSmokeIT.kt`
- Modify: `openbank-tpp-registry-service/src/test/kotlin/com/openbank/tppregistry/integration/TppRegistryIdempotencyFingerprintIT.kt`
- Modify: `openbank-tpp-registry-service/src/test/kotlin/com/openbank/tppregistry/infrastructure/rest/ExceptionMappersTest.kt`
- Create: `openbank-tpp-registry-service/src/main/kotlin/com/openbank/tppregistry/domain/model/TppRegistryErrorCode.kt`
- Modify: `openbank-tpp-registry-service/src/main/kotlin/com/openbank/tppregistry/application/usecase/TppRegistryService.kt`
- Modify and rename: `openbank-tpp-registry-service/src/main/kotlin/com/openbank/tppregistry/infrastructure/rest/ExceptionMappers.kt` → `EbaSyncUnavailableMapper.kt`
- Modify: `.github/scripts/service-local-exception-mappers-baseline.txt`
- Modify: `.github/scripts/error-code-catalogue-baseline.tsv`
- Generate: `docs/reference/error-codes.md`
- Generate: `openbank-libs/governance/error-model.openapi.yaml`

**Interfaces:**
- Consumes: `NotFound(clientMessage, errorCode, legacyError)`, `Conflict(clientMessage, errorCode, legacyError)`, and `DomainExceptionMapper.toResponse(DomainException)`.
- Produces: `TppRegistryErrorCode.TPP_NOT_FOUND`, `TppRegistryErrorCode.TPP_ALREADY_EXISTS`, and two domain exceptions mapped entirely by libs-runtime.

- [ ] **Step 1: Add failing real-HTTP 404 compatibility coverage**

Add the `TestSecurity`, Hamcrest, AssertJ, `Instant`, and `UUID` imports used by the final tests to `TppRegistryBootSmokeIT.kt`.

Add this test to the existing booted class, retaining both smoke tests:

```kotlin
@Test
@TestSecurity(user = "error-it", roles = ["ROLE_API"])
fun `missing TPP preserves the legacy body and adds the typed error contract`() {
    val tppId = "CZ-CNB-MISSING-${UUID.randomUUID().toString().take(8)}"

    val before = Instant.now()
    val response = Given { this } When { get("/api/v1/tpp-registry/$tppId") } Then {
        statusCode(404)
        contentType("application/json")
        body("error", equalTo("NOT_FOUND"))
        body("message", equalTo("TPP $tppId not found"))
        body("code", equalTo("TPP_NOT_FOUND"))
        body("type", equalTo("urn:openbank:error:tpp-not-found"))
        body("title", equalTo("The third party provider does not exist"))
        body("status", equalTo(404))
        body("detail", equalTo("TPP $tppId not found"))
        body("retryable", equalTo(false))
        body("instance", notNullValue())
        body("correlationId", notNullValue())
        body("traceId", notNullValue())
    }
    val after = Instant.now()
    val json = response.extract().body().jsonPath()
    val correlationId = json.getString("correlationId")
    assertThat(Instant.parse(json.getString("timestamp"))).isBetween(before, after)
    assertThat(json.getString("instance")).isEqualTo("urn:openbank:error-occurrence:$correlationId")
    assertThat(json.getString("traceId")).isEqualTo(correlationId)
}
```

Add a second missing-TPP test with `Accept: application/problem+json, application/json`; assert the selected `application/problem+json` content type and the same identifier relationships. Add a third real-HTTP test for blacklisting a missing TPP and assert its migrated 404 business contract. Pin `authz.enforce=false` in `InMemoryKafkaResource` so the blacklist test measures the business mapper rather than the absence of an OPA sidecar; leave production authorization and RBAC unchanged.

- [ ] **Step 2: Add failing real-HTTP 409 compatibility coverage**

Add the `equalTo`, `notNullValue`, and `Instant` imports to `TppRegistryIdempotencyFingerprintIT.kt`.

In `a use case failure releases the reservation so a retry with the same key and body is not stuck in-flight`, capture `before = Instant.now()`, retain the response returned by the first business-failure request, and assert:

```kotlin
statusCode(409)
contentType("application/json")
body("error", equalTo("CONFLICT"))
body("message", equalTo("TPP $tppId already registered"))
body("code", equalTo("TPP_ALREADY_EXISTS"))
body("type", equalTo("urn:openbank:error:tpp-already-exists"))
body("title", equalTo("The third party provider is already registered"))
body("status", equalTo(409))
body("detail", equalTo("TPP $tppId already registered"))
body("retryable", equalTo(false))
body("instance", notNullValue())
body("correlationId", notNullValue())
body("traceId", notNullValue())
```

Immediately after the request, capture `after = Instant.now()` and extract the JSON body. Assert that its parsed timestamp is between `before` and `after`, that `instance` is `urn:openbank:error-occurrence:<correlationId>`, and that `traceId` equals `correlationId`.

Replace the second business-failure assertions with:

```kotlin
statusCode(409)
body("error", equalTo("CONFLICT"))
body("message", equalTo("TPP $tppId already registered"))
body("code", equalTo("TPP_ALREADY_EXISTS"))
body("detail", equalTo("TPP $tppId already registered"))
```

Leave `IDEMPOTENCY_KEY_REUSED` and all other idempotency tests unchanged.

- [ ] **Step 3: Prove both HTTP tests are red before production edits**

Run:

```bash
./gradlew :openbank-tpp-registry-service:test \
  --tests '*TppRegistryBootSmokeIT' \
  --tests '*TppRegistryIdempotencyFingerprintIT'
```

Expected: FAIL on missing typed members such as `code`, while status and legacy `error` assertions still hold. Confirm both classes executed in their JUnit XML and neither was skipped.

- [ ] **Step 4: Replace local-mapper unit tests with kernel-equivalence tests**

In `ExceptionMappersTest.kt`, remove the imports of `TppAlreadyExistsException` and `TppNotFoundException` only after replacing their two tests; retain `EbaSyncUnavailableException`. Add:

```kotlin
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.api.error.ProblemDetail
import com.openbank.tppregistry.application.usecase.TppAlreadyExistsException
import com.openbank.tppregistry.application.usecase.TppNotFoundException
import java.time.Instant
```

Replace the first two tests with:

```kotlin
@Test
fun `not found preserves legacy error and adds the typed representation`() {
    val before = Instant.now()
    val response = DomainExceptionMapper().toResponse(TppNotFoundException("TPP CZ-1 not found"))
    val after = Instant.now()

    assertThat(response.status).isEqualTo(404)
    val problem = response.entity as ProblemDetail
    assertThat(problem.error).isEqualTo("NOT_FOUND")
    assertThat(problem.message).isEqualTo("TPP CZ-1 not found")
    assertThat(problem.code).isEqualTo("TPP_NOT_FOUND")
    assertThat(problem.type).isEqualTo("urn:openbank:error:tpp-not-found")
    assertThat(problem.title).isEqualTo("The third party provider does not exist")
    assertThat(problem.status).isEqualTo(404)
    assertThat(problem.detail).isEqualTo("TPP CZ-1 not found")
    assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
    assertThat(problem.traceId).isEqualTo(problem.correlationId)
    assertThat(problem.retryable).isFalse()
    assertThat(problem.timestamp).isBetween(before, after)
}

@Test
fun `already exists preserves legacy error and adds the typed representation`() {
    val before = Instant.now()
    val response = DomainExceptionMapper().toResponse(TppAlreadyExistsException("TPP CZ-1 already registered"))
    val after = Instant.now()

    assertThat(response.status).isEqualTo(409)
    val problem = response.entity as ProblemDetail
    assertThat(problem.error).isEqualTo("CONFLICT")
    assertThat(problem.message).isEqualTo("TPP CZ-1 already registered")
    assertThat(problem.code).isEqualTo("TPP_ALREADY_EXISTS")
    assertThat(problem.type).isEqualTo("urn:openbank:error:tpp-already-exists")
    assertThat(problem.title).isEqualTo("The third party provider is already registered")
    assertThat(problem.status).isEqualTo(409)
    assertThat(problem.detail).isEqualTo("TPP CZ-1 already registered")
    assertThat(problem.instance).isEqualTo("urn:openbank:error-occurrence:${problem.correlationId}")
    assertThat(problem.traceId).isEqualTo(problem.correlationId)
    assertThat(problem.retryable).isFalse()
    assertThat(problem.timestamp).isBetween(before, after)
}
```

Keep the existing EBA test and `body` helper unchanged. Run:

```bash
./gradlew :openbank-tpp-registry-service:compileTestKotlin
```

Expected before production edits: compilation fails because the existing `RuntimeException` subclasses do not satisfy `DomainExceptionMapper.toResponse(DomainException)`.

- [ ] **Step 5: Add the minimal domain catalogue and exception hierarchy**

Create `TppRegistryErrorCode.kt`:

```kotlin
// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tppregistry.domain.model

import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode

/** TPP registry failures exposed through the shared typed error model (ADR-0326). */
enum class TppRegistryErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    TPP_NOT_FOUND(ErrorCategory.NOT_FOUND, "The third party provider does not exist"),
    TPP_ALREADY_EXISTS(ErrorCategory.CONFLICT, "The third party provider is already registered"),
    ;

    override val code: String get() = name
}
```

Add these imports to `TppRegistryService.kt`:

```kotlin
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound
```

Replace only the two exception declarations, leaving `ConsentNotFoundException` and `EbaSyncUnavailableException` unchanged:

```kotlin
class TppNotFoundException(msg: String) :
    NotFound(
        clientMessage = msg,
        errorCode = TppRegistryErrorCode.TPP_NOT_FOUND,
        legacyError = "NOT_FOUND",
    )

class TppAlreadyExistsException(msg: String) :
    Conflict(
        clientMessage = msg,
        errorCode = TppRegistryErrorCode.TPP_ALREADY_EXISTS,
        legacyError = "CONFLICT",
    )
```

Expand the pre-existing wildcard imports in `TppRegistryService.kt` to explicit imports, including `TppRegistryErrorCode`, because touching the file activates ktlint's no-wildcard-imports rule. Existing `.hasMessage(...)` service tests must remain unchanged and green.

- [ ] **Step 6: Remove only the two migrated local mappers**

In `ExceptionMappers.kt`, delete the `TppAlreadyExistsException` and `TppNotFoundException` imports and these complete declarations:

```kotlin
@Provider
class TppNotFoundMapper : ExceptionMapper<TppNotFoundException> {
    override fun toResponse(e: TppNotFoundException): Response =
        Response.status(404).entity(mapOf("error" to "NOT_FOUND", "message" to e.message)).build()
}

@Provider
class TppAlreadyExistsMapper : ExceptionMapper<TppAlreadyExistsException> {
    override fun toResponse(e: TppAlreadyExistsException): Response =
        Response.status(409).entity(mapOf("error" to "CONFLICT", "message" to e.message)).build()
}
```

Retain `Response`, `ExceptionMapper`, `@Provider`, the explanatory generic-mapper comment, and the complete `EbaSyncUnavailableMapper`. With only one top-level declaration left, detekt `MatchingDeclarationName` requires renaming the file rather than suppressing the rule:

```bash
git mv openbank-tpp-registry-service/src/main/kotlin/com/openbank/tppregistry/infrastructure/rest/ExceptionMappers.kt \
  openbank-tpp-registry-service/src/main/kotlin/com/openbank/tppregistry/infrastructure/rest/EbaSyncUnavailableMapper.kt
```

Update the remaining EBA row in both the service-local mapper baseline and `detekt-baseline.xml` to the new path. Remove the two migrated `MagicNumber` rows from `detekt-baseline.xml`. Run `ktlintFormat`, retain only the EBA response layout change, and delete the obsolete `ExceptionMappers.kt` block from `ktlint-baseline.xml`; do not carry the old violation forward under a new filename.

- [ ] **Step 7: Shrink the mapper baseline and append catalogue rows**

Delete only these rows from `.github/scripts/service-local-exception-mappers-baseline.txt`:

```text
openbank-tpp-registry-service	openbank-tpp-registry-service/src/main/kotlin/com/openbank/tppregistry/infrastructure/rest/ExceptionMappers.kt	TppNotFoundMapper
openbank-tpp-registry-service	openbank-tpp-registry-service/src/main/kotlin/com/openbank/tppregistry/infrastructure/rest/ExceptionMappers.kt	TppAlreadyExistsMapper
```

Insert these rows in code-sorted order in `.github/scripts/error-code-catalogue-baseline.tsv`, after `SERVICE_UNAVAILABLE` and before `UNAUTHORIZED`:

```text
TPP_ALREADY_EXISTS	CONFLICT	false	The third party provider is already registered
TPP_NOT_FOUND	NOT_FOUND	false	The third party provider does not exist
```

- [ ] **Step 8: Regenerate and verify the catalogue and ratchet**

Run:

```bash
python3 .github/scripts/gen-error-code-catalogue.py
python3 .github/scripts/check-error-code-catalogue.py --root .
python3 .github/scripts/gen-error-code-catalogue.py --check
python3 .github/scripts/check-service-local-exception-mappers.py --root .
```

Expected: both TPP codes appear in generated outputs, all checks exit 0, and only the EBA row remains for tpp-registry in the mapper baseline.

- [ ] **Step 9: Run focused GREEN tests and commit the working migration**

Run:

```bash
./gradlew :openbank-tpp-registry-service:test \
  --tests '*ExceptionMappersTest' \
  --tests '*TppRegistryServiceTest' \
  --tests '*TppRegistryBootSmokeIT' \
  --tests '*TppRegistryIdempotencyFingerprintIT'
```

Expected: PASS with all four named classes present in JUnit XML, zero failures/errors, and zero skipped tests in those classes.

Commit:

```bash
git add openbank-tpp-registry-service .github/scripts docs/reference/error-codes.md openbank-libs/governance/error-model.openapi.yaml
git diff --cached --check
git commit -s -S -m "feat(tpp-registry): migrate business errors to the kernel"
```

### Task 2: Publish the additive OpenAPI and authored documentation

**Files:**
- Modify: `openbank-tpp-registry-service/src/main/resources/openapi.yaml`
- Modify: `openbank-tpp-registry-service/src/main/resources/docs/03-api.en.md`
- Modify: `openbank-tpp-registry-service/src/main/resources/docs/03-api.cs.md`
- Modify: `openbank-tpp-registry-service/src/main/resources/docs/02-architecture.en.md`
- Modify: `openbank-tpp-registry-service/src/main/resources/docs/02-architecture.cs.md`

**Interfaces:**
- Consumes: actual `ProblemDetail` and `ApiError` JSON emitted in Task 1.
- Produces: `components.schemas.TppRegistryError`, `TppRegistrationConflict`, typed business 404/409 documentation, and matching bilingual service documentation.

- [ ] **Step 1: Attach the business error schema without weakening idempotency**

In `openapi.yaml`, replace the registration 409 `$ref` with:

```yaml
        '409':
          description: >-
            Duplicate TPP registration (TPP_ALREADY_EXISTS) or an Idempotency-Key conflict
            (IDEMPOTENCY_KEY_REUSED or IDEMPOTENCY_REQUEST_IN_PROGRESS).
          content:
            application/json:
              schema:
                $ref: '#/components/schemas/TppRegistrationConflict'
```

The initial `anyOf` representation was rejected by the repository classifier as a breaking response-body type change from `object` to `any`. `TppRegistrationConflict` therefore remains a root `object`, with the five common `ApiError` members required and a closed `code` enum. OpenAPI 3.1 `allOf`/`if`/`then`/`else` requires the business members for `TPP_ALREADY_EXISTS` and prevents non-null business-only members on either idempotency variant. Do not replace it with overlapping `oneOf`.

Keep GET-by-id 404's `NotFound` response reference, but change that component's schema to `TppRegistryError` and its description to `TPP not found`. Add this response beside blacklist's existing 200/409 responses:

```yaml
        '404':
          $ref: '#/components/responses/NotFound'
```

Do not change blacklist 409 or sync 409. Add these schemas immediately before `RegisterTppRequest`:

```yaml
    TppRegistryError:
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
      required: [error, message]

    TppRegistrationConflict:
      description: >-
        Duplicate-registration problem detail or idempotency ApiError. The closed code vocabulary
        selects the variant: TPP_ALREADY_EXISTS requires the RFC 9457 and legacy members; the two
        idempotency codes carry only the canonical ApiError members.
      type: object
      required: [code, message, status, traceId, timestamp]
      properties:
        error: {type: string}
        type: {type: string}
        title: {type: string}
        status: {type: integer, format: int32, const: 409}
        detail: {type: string}
        instance: {type: string}
        code:
          type: string
          enum: [TPP_ALREADY_EXISTS, IDEMPOTENCY_KEY_REUSED, IDEMPOTENCY_REQUEST_IN_PROGRESS]
        correlationId: {type: string}
        retryable: {type: boolean}
        traceId: {type: string, minLength: 1}
        message: {type: string, minLength: 1}
        timestamp: {type: string, format: date-time}
      allOf:
        - if:
            required: [code]
            properties:
              code: {const: TPP_ALREADY_EXISTS}
          then:
            required: [error, type, title, detail, instance, correlationId, retryable]
            properties:
              error: {const: CONFLICT}
              type: {const: urn:openbank:error:tpp-already-exists}
              title: {const: The third party provider is already registered}
              detail: {type: string, minLength: 1}
              instance: {type: string, minLength: 1}
              correlationId: {type: string, minLength: 1}
              retryable: {const: false}
          else:
            properties:
              error: {type: 'null'}
              type: {type: 'null'}
              title: {type: 'null'}
              detail: {type: 'null'}
              instance: {type: 'null'}
              correlationId: {type: 'null'}
              retryable: {type: 'null'}
```

Add the version rationale and bump only the API-contract version:

```yaml
  # 1.2.0 -> 1.3.0 (ADR-0326 phase b): additive typed members on legacy business error bodies.
  version: 1.3.0
```

- [ ] **Step 2: Validate the contract and classify the exact diff**

Run route conformance on the working tree:

```bash
python3 .github/scripts/check-openapi-route-conformance.py \
  --service openbank-tpp-registry-service --enforce
```

`check-api-contract.py` reads `git diff <base> HEAD`, not uncommitted files. Run it immediately after the contract commit in Step 5:

```bash
BASE=$(git merge-base HEAD origin/main)
python3 .github/scripts/check-api-contract.py --base "$BASE" --enforce \
  --oasdiff /Users/jiri.raska/Developer/open-bank-oss/.agent-work/gate-17518-tools/bin/oasdiff
```

Expected: route conformance exits 0 and the classifier accepts tpp-registry-service 1.2.0 to 1.3.0 as additive MINOR. Any other classification stops delivery for re-evaluation.

- [ ] **Step 3: Update English authored documentation**

In `03-api.en.md`, change both stale `1.0.0` version references to `1.3.0`. Change the duplicate-registration sentence to:

```markdown
New entries are created `ACTIVE`. Duplicate `tppId` → `409` with legacy `error=CONFLICT`, typed `code=TPP_ALREADY_EXISTS`, and the established message `TPP <id> already registered`. Returns `201` with the created `TppEntry`.
```

Append to the blacklist paragraph:

```markdown
A missing `tppId` returns `404` with legacy `error=NOT_FOUND`, typed `code=TPP_NOT_FOUND`, and `TPP <id> not found` in both `message` and `detail`.
```

Replace the complete error-model section with:

```markdown
## Error model

`TppNotFoundException` and `TppAlreadyExistsException` use libs-runtime's `DomainExceptionMapper` (ADR-0326). Their responses preserve the legacy `error` and `message` members and add RFC 9457/`ApiError`-compatible members (`type`, `title`, `status`, `detail`, `instance`, `code`, `correlationId`, `retryable`, `traceId`, and `timestamp`). `message` and `detail` carry the same established caller-safe text; `retryable` is `false`.

| Exception | HTTP | Legacy `error` | Typed `code` |
|---|---|---|---|
| `TppNotFoundException` | 404 | `NOT_FOUND` | `TPP_NOT_FOUND` |
| `TppAlreadyExistsException` | 409 | `CONFLICT` | `TPP_ALREADY_EXISTS` |

The OpenAPI `TppRegistryError` schema documents the business 404 responses. Registration 409 uses `TppRegistrationConflict`: common `ApiError` members are required, a closed three-value `code` selects the variant, and OpenAPI 3.1 conditional constraints distinguish the business problem detail from the pure idempotency `ApiError`. Empty objects, unknown codes, and mixed non-null variants are invalid. Blacklist 409 remains `IdempotencyConflict`, and sync 409 remains `IdempotencyRequestInProgress`.

`EbaSyncUnavailableException` deliberately retains its local `EbaSyncUnavailableMapper` and legacy 503 body (`error=SERVICE_UNAVAILABLE`, fixed message). `IllegalArgumentException` remains with the canonical libs mapper (ADR-0049 D4).
```

In `02-architecture.en.md`, replace the `rest.EbaSyncUnavailableMapper` bullet with:

```markdown
- `rest.EbaSyncUnavailableMapper` — retains only the local `EbaSyncUnavailableException`→503 mapping. `TppNotFoundException` and `TppAlreadyExistsException` are kernel `NotFound`/`Conflict` subtypes handled by libs-runtime's `DomainExceptionMapper` (ADR-0326), preserving legacy `error`/`message` while adding typed problem details. `IllegalArgumentException` is deliberately left to the libs-provided canonical mapper (ADR-0049 D4).
```

- [ ] **Step 4: Update Czech authored documentation**

In `03-api.cs.md`, change both stale `1.0.0` version references to `1.3.0`. Change the duplicate-registration sentence to:

```markdown
Nové záznamy vznikají jako `ACTIVE`. Duplicitní `tppId` → `409` se starým `error=CONFLICT`, typovým `code=TPP_ALREADY_EXISTS` a zachovanou zprávou `TPP <id> already registered`. Vrací `201` s vytvořeným `TppEntry`.
```

Append to the blacklist paragraph:

```markdown
Chybějící `tppId` vrací `404` se starým `error=NOT_FOUND`, typovým `code=TPP_NOT_FOUND` a zprávou `TPP <id> not found` v obou členech `message` a `detail`.
```

Replace the complete error-model section with:

```markdown
## Chybový model

`TppNotFoundException` a `TppAlreadyExistsException` používají `DomainExceptionMapper` z libs-runtime (ADR-0326). Odpovědi zachovávají staré členy `error` a `message` a přidávají RFC 9457/`ApiError` členy (`type`, `title`, `status`, `detail`, `instance`, `code`, `correlationId`, `retryable`, `traceId` a `timestamp`). `message` a `detail` nesou stejný zachovaný text bez interních detailů; `retryable` je `false`.

| Výjimka | HTTP | Starý `error` | Typový `code` |
|---|---|---|---|
| `TppNotFoundException` | 404 | `NOT_FOUND` | `TPP_NOT_FOUND` |
| `TppAlreadyExistsException` | 409 | `CONFLICT` | `TPP_ALREADY_EXISTS` |

Schéma `TppRegistryError` v OpenAPI dokumentuje obchodní odpovědi 404. Registrační 409 používá `TppRegistrationConflict`: společné členy `ApiError` jsou povinné, uzavřený tříhodnotový `code` vybírá variantu a podmíněná omezení OpenAPI 3.1 rozlišují obchodní problem detail od čistého idempotenčního `ApiError`. Prázdné objekty, neznámé kódy a smíšené nenullové varianty jsou neplatné. Blacklist 409 zůstává `IdempotencyConflict` a sync 409 `IdempotencyRequestInProgress`.

`EbaSyncUnavailableException` záměrně zachovává lokální `EbaSyncUnavailableMapper` a staré tělo 503 (`error=SERVICE_UNAVAILABLE`, pevná zpráva). `IllegalArgumentException` zůstává kanonickému mapperu z libs (ADR-0049 D4).
```

In `02-architecture.cs.md`, replace the `rest.EbaSyncUnavailableMapper` bullet with:

```markdown
- `rest.EbaSyncUnavailableMapper` — ponechává pouze lokální mapování `EbaSyncUnavailableException`→503. `TppNotFoundException` a `TppAlreadyExistsException` jsou kernel podtypy `NotFound`/`Conflict` obsluhované `DomainExceptionMapper` z libs-runtime (ADR-0326); zachovávají staré `error`/`message` a přidávají typované problem details. `IllegalArgumentException` je záměrně ponechán kanonickému mapperu z libs (ADR-0049 D4).
```

- [ ] **Step 5: Verify authored docs, commit the contract, and classify HEAD**

Run:

```bash
./gradlew :openbank-tpp-registry-service:verifyServiceDocs
```

Expected: PASS with no generated or bilingual-doc drift. Commit and classify the committed diff:

```bash
git add openbank-tpp-registry-service/src/main/resources
git diff --cached --check
git commit -s -S -m "feat(tpp-registry): document typed business errors"
BASE=$(git merge-base HEAD origin/main)
python3 .github/scripts/check-api-contract.py --base "$BASE" --enforce \
  --oasdiff /Users/jiri.raska/Developer/open-bank-oss/.agent-work/gate-17518-tools/bin/oasdiff
```

### Task 3: Final verification, independent review, and pull request

**Files:**
- Modify only if verification finds a scoped defect: files from Tasks 1–2.
- Create outside tracked deliverables: `.agent-work/adr0326-tpp-registry/` logs and PR body.

**Interfaces:**
- Consumes: the complete signed branch and its actual merge-base with current `origin/main`.
- Produces: verified diff, two independent reviews with findings resolved, real PR number, and fresh required-check results.

- [ ] **Step 1: Run the clean service gate**

Run:

```bash
./gradlew :openbank-tpp-registry-service:build --rerun-tasks
./gradlew :openbank-tpp-registry-service:ktlintCheck \
  :openbank-tpp-registry-service:detekt \
  :openbank-tpp-registry-service:koverVerify \
  :openbank-tpp-registry-service:quarkusBuild
```

Expected: both commands exit 0 and every named task actually appears in output. Parse every `TEST-*.xml`; report tests, failures, errors, and skipped separately. Identify folder Pact replay and any broker-gated skips explicitly. Do not clear the shared Gradle cache or kill another agent's daemon.

- [ ] **Step 2: Run governance and repository checks on final HEAD**

Run the catalogue/ratchet checks from Task 1, API checks from Task 2, plus:

```bash
python3 .github/scripts/test_error_code_catalogue.py
python3 .github/scripts/test_gen_error_code_catalogue.py
python3 .github/scripts/test_service_local_exception_mappers.py
.github/scripts/check-duplicate-yaml-keys.sh
git diff --check origin/main...HEAD
git status --short
```

Expected: all applicable checks pass and the tracked worktree is clean. Any UNFALSIFIED or environmental FAIL remains explicitly unresolved, never relabelled PASS.

- [ ] **Step 3: Obtain two independent reviews and resolve findings**

Dispatch two read-only review subagents with the spec, plan, base SHA, and full diff. Give one correctness/HTTP compatibility/OpenAPI focus and the other catalogue/ratchet/test-quality/security/scope focus. Fix every confirmed finding in this branch, rerun affected checks, and have the relevant reviewer verify the resolution. Do not dispatch implementation or exploration subagents.

- [ ] **Step 4: Push, open the PR, and run the complete local gate manifest**

Fetch and check fresh `origin/main` and open-PR file collisions before pushing. Push `feat/tpp-registry-kernel-error-model`, then create a PR from the repository template with `Refs #11610`. The summary must state the two migrated exceptions, exact compatibility guarantees, unchanged EBA/idempotency contracts, OpenAPI MINOR, tests/skips, and absence of live-cluster or SLO mutation.

With the real PR number and body, run:

```bash
PR_DIFF_BASE=$(git merge-base HEAD origin/main) BASE_REF=$(git merge-base HEAD origin/main) \
  GITHUB_REPOSITORY=JiRaska/open-bank-oss PR_NUMBER=<real-pr-number> \
  PR_BODY="$(gh pr view <real-pr-number> --json body -q .body)" \
  python3 .github/scripts/run-gates.py --all
```

Record PASS/WARN/FAIL/UNFALSIFIED separately. Resolve every owned failure with a new signed commit and repeat affected reviews/checks. Never call an unfalsified gate a pass.

- [ ] **Step 5: Verify required CI and leave merge disabled**

Wait until every required check is green on the final remote HEAD and verify that SHA equals local HEAD. Inspect actual job/step conclusions, including service build and test totals. Verify `autoMergeRequest=null`; do not merge without a new explicit owner approval naming this PR.

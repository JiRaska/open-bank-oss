# Kernel Error Model Phase C Foundation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Ship ADR-0326 phase-C measurement and a test-proven, per-service opt-in that demotes raw JDK exceptions to safe HTTP 500 responses without changing any deployed service now.

**Architecture:** A shared libs-runtime rendering helper preserves the legacy response unless `openbank.api.errors.generic-jdk-mappers.demote=true`; constructor injection has no Kotlin default, and an explicit no-arg constructor keeps direct unit-test call sites working with demotion off. A Prometheus recording rule aggregates the existing bounded counter, and a dedicated Grafana dashboard exposes both triage rates and raw-series presence so missing telemetry cannot be mistaken for a measured zero.

**Tech Stack:** Kotlin, Quarkus/JAX-RS, MicroProfile Config, Micrometer, JUnit 5, AssertJ, RestAssured, PrometheusRule/PromQL, promtool, Grafana JSON, Python 3/PyYAML, Gradle.

## Global Constraints

- Do not set `openbank.api.errors.generic-jdk-mappers.demote=true` in any production or GitOps service configuration; only the test profile may opt in.
- While the flag is off, preserve legacy statuses, codes, messages, and headers exactly.
- While the flag is on, return HTTP 500, `INTERNAL_ERROR`, the constant message `Internal server error`, and `Content-Type: application/json`; never render the exception's own message.
- Keep `mapped` and concrete `thrown` metric labels and record the status actually returned.
- No service counter is considered read by this change; no availability SLO changes and no money-path flip are in scope.
- Do not change `WebApplicationExceptionMapper`, policy mappers, phase-B baselines, `version.txt`, `CHANGELOG.md`, or `quarkus.application.version`.
- Sign every commit with `git commit -s -S`; use `Refs #11610`, never `Closes`, in the PR.
- Follow TDD: run each new behavioral test before implementation and retain its observed red result.

---

### Task 1: Default-off generic JDK mapper demotion

**Files:**
- Modify: `openbank-libs-runtime/src/main/kotlin/com/openbank/libs/api/error/CommonExceptionMappers.kt`
- Create: `openbank-libs-runtime/src/test/kotlin/com/openbank/libs/api/error/GenericJdkMapperDemotionTest.kt`
- Modify: `openbank-notification-service/src/test/kotlin/com/openbank/notification/integration/DomainExceptionMapperIT.kt`
- Create: `openbank-notification-service/src/test/kotlin/com/openbank/notification/integration/GenericJdkMapperDemotionIT.kt`
- Modify: `openbank-libs/docs/error-model.md`

**Interfaces:**
- Produces: `internal const val GENERIC_JDK_MAPPER_DEMOTE_PROPERTY = "openbank.api.errors.generic-jdk-mappers.demote"`.
- Produces: each generic mapper has an `@Inject` constructor taking a non-defaulted Kotlin `Boolean` supplied by MicroProfile Config, an explicit no-arg constructor selecting `false`, and an internal mutable property for direct unit-test setup.
- Produces: `private fun genericJdkResponse(mapped: String, exception: Throwable, legacyStatus: Int, legacyCode: String, legacyMessage: String, demote: Boolean): Response`.
- Consumes: existing `apiError(...)`, `ApiErrorMetrics.genericMapperFired(...)`, and the test-only `/test/error-model` probe.

- [x] **Step 1: Write failing unit and real-HTTP tests**

Create `GenericJdkMapperDemotionTest.kt` with a fresh `SimpleMeterRegistry` per test. Its core cases are:

```kotlin
@Test
fun `flag defaults off and preserves the legacy response`() {
    val response = IllegalArgumentExceptionMapper().toResponse(IllegalArgumentException("bad input"))
    assertThat(response.status).isEqualTo(400)
    assertThat(response.mediaType).isNull()
    assertThat((response.entity as ApiError).message).isEqualTo("bad input")
}

@Test
fun `opt-in demotes all three mappers and counts the actual 500`() {
    val responses = listOf(
        IllegalArgumentExceptionMapper().apply { demoteGenericJdkMappers = true }
            .toResponse(IllegalArgumentException("secret argument")),
        IllegalStateExceptionMapper().apply { demoteGenericJdkMappers = true }
            .toResponse(IllegalStateException("secret state")),
        NoSuchElementExceptionMapper().apply { demoteGenericJdkMappers = true }
            .toResponse(NoSuchElementException("secret lookup")),
    )
    responses.forEach { response ->
        val body = response.entity as ApiError
        assertThat(response.status).isEqualTo(500)
        assertThat(response.mediaType).isEqualTo(MediaType.APPLICATION_JSON_TYPE)
        assertThat(body.code).isEqualTo("INTERNAL_ERROR")
        assertThat(body.message).isEqualTo("Internal server error").doesNotContain("secret")
    }
    assertThat(fired("IllegalArgumentException", "IllegalArgumentException", "500")).isEqualTo(1.0)
    assertThat(fired("IllegalStateException", "IllegalStateException", "500")).isEqualTo(1.0)
    assertThat(fired("NoSuchElementException", "NoSuchElementException", "500")).isEqualTo(1.0)
}

@Test
fun `demotion retains the concrete cancellation class`() {
    IllegalStateExceptionMapper().apply { demoteGenericJdkMappers = true }
        .toResponse(CancellationException("cancelled"))
    assertThat(fired("IllegalStateException", "CancellationException", "500")).isEqualTo(1.0)
}
```

Use the same registry setup and `fired(...)` helper as `GenericMapperFiringMetricTest`. Add two probe endpoints beside `/illegal-state` in `DomainExceptionMapperIT.kt`:

```kotlin
@GET
@Path("/illegal-argument")
fun illegalArgument(): String = throw IllegalArgumentException("an internal argument detail")

@GET
@Path("/no-such-element")
fun noSuchElement(): String = throw NoSuchElementException("an internal lookup detail")
```

Create `GenericJdkMapperDemotionIT.kt`:

```kotlin
package com.openbank.notification.integration

import com.openbank.libs.testing.containers.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.CoreMatchers.equalTo
import org.hamcrest.Matchers.not
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test

class GenericJdkDemotionProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> =
        mapOf("openbank.api.errors.generic-jdk-mappers.demote" to "true")
}

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(GenericJdkDemotionProfile::class)
class GenericJdkMapperDemotionIT {
    @Inject lateinit var registry: MeterRegistry

    @Test
    fun `test-only opt-in demotes all three real HTTP responses`() {
        val cases = listOf(
            Triple("illegal-argument", "IllegalArgumentException", "an internal argument detail"),
            Triple("illegal-state", "IllegalStateException", "an internal invariant"),
            Triple("no-such-element", "NoSuchElementException", "an internal lookup detail"),
        )
        cases.forEach { (path, mapped, internalText) ->
            fun fired() = registry.find("openbank.api.generic_exception_mapper.fired")
                .tag("mapped", mapped).tag("thrown", mapped).tag("status", "500")
                .counters().sumOf { it.count() }
            val before = fired()
            given().`when`().get("/test/error-model/$path").then()
                .statusCode(500)
                .contentType("application/json")
                .body("code", equalTo("INTERNAL_ERROR"))
                .body("message", equalTo("Internal server error"))
                .body(not(containsString(internalText)))
            assertThat(fired()).isEqualTo(before + 1.0)
        }
    }
}
```

Retain the file's SPDX header and use separate imports in the final ktlint-sorted form.

- [x] **Step 2: Run the real-HTTP test before implementation**

Run: `./gradlew :openbank-notification-service:test --tests '*GenericJdkMapperDemotionIT'`

Expected: FAIL; the existing mappers still answer 400/422/404 instead of 500. This is the behavioral red proof, including real Quarkus configuration injection.

- [x] **Step 3: Run the unit test before implementation**

Run: `./gradlew :openbank-libs-runtime:test --tests '*GenericJdkMapperDemotionTest'`

Expected: FAIL during Kotlin compilation because `demoteGenericJdkMappers` does not exist.

- [x] **Step 4: Implement the narrow default-off branch**

Add `MediaType` and `org.eclipse.microprofile.config.inject.ConfigProperty` imports and this helper near `apiError(...)`:

```kotlin
internal const val GENERIC_JDK_MAPPER_DEMOTE_PROPERTY =
    "openbank.api.errors.generic-jdk-mappers.demote"

private fun genericJdkResponse(
    mapped: String,
    exception: Throwable,
    legacyStatus: Int,
    legacyCode: String,
    legacyMessage: String,
    demote: Boolean,
): Response {
    val status = if (demote) ErrorCode.INTERNAL_ERROR.httpStatus else legacyStatus
    val code = if (demote) ErrorCode.INTERNAL_ERROR.code else legacyCode
    val message = if (demote) "Internal server error" else legacyMessage
    return Response.status(status)
        .entity(apiError(status, code, message))
        .apply { if (demote) type(MediaType.APPLICATION_JSON) }
        .build()
        .also { ApiErrorMetrics.genericMapperFired(mapped, exception, it.status) }
}
```

Add the configuration and explicit no-arg constructor independently to all three mapper classes. The constructor parameter must not carry a Kotlin default; the annotation supplies it instead:

```kotlin
@Provider
class IllegalArgumentExceptionMapper public constructor() : ExceptionMapper<IllegalArgumentException> {
    internal var demoteGenericJdkMappers: Boolean = false

    @Inject
    internal constructor(
        @ConfigProperty(name = GENERIC_JDK_MAPPER_DEMOTE_PROPERTY, defaultValue = "false")
        demoteGenericJdkMappers: Boolean,
    ) : this() {
        this.demoteGenericJdkMappers = demoteGenericJdkMappers
    }

    // toResponse(...) as below
}
```

Use the corresponding exception type for `IllegalStateExceptionMapper` and
`NoSuchElementExceptionMapper`, retaining the existing warning log in the former.

Replace their response paths with these exact calls; retain the existing warning log in `IllegalStateExceptionMapper` and remove only its now-duplicated direct metric call:

```kotlin
// IllegalArgumentExceptionMapper
override fun toResponse(exception: IllegalArgumentException): Response = genericJdkResponse(
    "IllegalArgumentException", exception, 400, ErrorCode.VALIDATION_ERROR.code,
    exception.message ?: "Invalid request", demoteGenericJdkMappers,
)

// IllegalStateExceptionMapper, after its existing log statement
return genericJdkResponse(
    "IllegalStateException", exception, 422, "BUSINESS_RULE_VIOLATION",
    exception.message ?: "Business rule violation", demoteGenericJdkMappers,
)

// NoSuchElementExceptionMapper
override fun toResponse(exception: NoSuchElementException): Response = genericJdkResponse(
    "NoSuchElementException", exception, 404, ErrorCode.NOT_FOUND.code,
    exception.message ?: "Resource not found", demoteGenericJdkMappers,
)
```

- [x] **Step 5: Run focused regression and opt-in tests**

Run:

```bash
./gradlew :openbank-libs-runtime:test \
  --tests '*GenericJdkMapperDemotionTest' \
  --tests '*GenericMapperFiringMetricTest' \
  --tests '*CommonExceptionMappersTest'
./gradlew :openbank-notification-service:test \
  --tests '*GenericJdkMapperDemotionIT' \
  --tests '*DomainExceptionMapperIT'
```

Expected: PASS; the second suite proves both default-off and test-profile opt-in through real HTTP.

- [x] **Step 6: Commit the runtime foundation**

```bash
git add \
  openbank-libs-runtime/src/main/kotlin/com/openbank/libs/api/error/CommonExceptionMappers.kt \
  openbank-libs-runtime/src/test/kotlin/com/openbank/libs/api/error/GenericJdkMapperDemotionTest.kt \
  openbank-notification-service/src/test/kotlin/com/openbank/notification/integration/DomainExceptionMapperIT.kt \
  openbank-notification-service/src/test/kotlin/com/openbank/notification/integration/GenericJdkMapperDemotionIT.kt
git commit -s -S -m "feat(libs): add opt-in generic mapper demotion"
```

### Task 2: Record generic-mapper firing rates with a falsifiable PromQL test

**Files:**
- Create: `openbank-infra/gitops/components/observability/prometheus-rules-error-model.yaml`
- Create: `openbank-infra/tests/promtool/error_model_recording_test.yaml`

**Interfaces:**
- Consumes: `openbank_api_generic_exception_mapper_fired_total{service,mapped,thrown,status}`.
- Produces: `openbank:api_generic_exception_mapper_fired:rate5m{service,mapped,thrown,status}`.

- [x] **Step 1: Write the recording-rule test before the rule exists**

Create `error_model_recording_test.yaml`:

```yaml
rule_files:
  - prometheus-rules-error-model.yaml
evaluation_interval: 1m
tests:
  - interval: 1m
    input_series:
      - series: 'openbank_api_generic_exception_mapper_fired_total{pod="a",service="openbank-notification-service",mapped="IllegalStateException",thrown="IllegalStateException",status="422"}'
        values: "0+60x10"
      - series: 'openbank_api_generic_exception_mapper_fired_total{pod="b",service="openbank-notification-service",mapped="IllegalStateException",thrown="IllegalStateException",status="422"}'
        values: "0+30x10"
      - series: 'openbank_api_generic_exception_mapper_fired_total{pod="c",service="openbank-referral-service",mapped="IllegalStateException",thrown="CancellationException",status="422"}'
        values: "0+60x10"
    promql_expr_test:
      - expr: 'openbank:api_generic_exception_mapper_fired:rate5m'
        eval_time: 5m
        exp_samples:
          - labels: 'openbank:api_generic_exception_mapper_fired:rate5m{mapped="IllegalStateException",service="openbank-notification-service",status="422",thrown="IllegalStateException"}'
            value: 1.5
          - labels: 'openbank:api_generic_exception_mapper_fired:rate5m{mapped="IllegalStateException",service="openbank-referral-service",status="422",thrown="CancellationException"}'
            value: 1
```

- [x] **Step 2: Verify the test fails without its rule**

Run: `bash openbank-infra/tests/promtool/run.sh openbank-infra/tests/promtool/error_model_recording_test.yaml`

Expected: FAIL because `prometheus-rules-error-model.yaml` cannot be read.

- [x] **Step 3: Add the recording rule**

Create `prometheus-rules-error-model.yaml`:

```yaml
apiVersion: monitoring.coreos.com/v1
kind: PrometheusRule
metadata:
  name: openbank-error-model-recording
  namespace: observability
  labels:
    app.kubernetes.io/part-of: observability
spec:
  groups:
    - name: openbank.error-model
      rules:
        - record: openbank:api_generic_exception_mapper_fired:rate5m
          expr: |
            sum by (service, mapped, thrown, status) (
              rate(openbank_api_generic_exception_mapper_fired_total[5m])
            )
```

- [x] **Step 4: Verify the shipped rule and its aggregation**

Run: `bash openbank-infra/tests/promtool/run.sh openbank-infra/tests/promtool/error_model_recording_test.yaml`

Expected: PASS; two pods aggregate to 1.5/s while `service`, `mapped`, `thrown`, and `status` stay distinct.

- [x] **Step 5: Commit the recording rule and test**

```bash
git add openbank-infra/gitops/components/observability/prometheus-rules-error-model.yaml \
  openbank-infra/tests/promtool/error_model_recording_test.yaml
git commit -s -S -m "feat(infra): record generic mapper firing rates"
```

### Task 3: Dashboard, complete verification, and PR publication

**Files:**
- Create: `openbank-infra/gitops/components/observability/dashboard-openbank-error-model.yaml`
- Modify: `docs/superpowers/plans/2026-11-28-kernel-error-model-phase-c-foundation.md`

**Interfaces:**
- Consumes: both metric forms produced by Tasks 1–2.
- Produces: Grafana dashboard UID `openbank-error-model` with a visible not-measured warning.

- [x] **Step 1: Verify the dashboard guard can fail**

Run this before creating the dashboard:

```bash
python3 - <<'PY'
import json, pathlib, yaml
p = pathlib.Path('openbank-infra/gitops/components/observability/dashboard-openbank-error-model.yaml')
doc = yaml.safe_load(p.read_text())
dash = json.loads(doc['data']['openbank-error-model.json'])
assert dash['uid'] == 'openbank-error-model'
assert len(dash['panels']) == 4
assert 'not measured' in dash['panels'][0]['options']['content']
print('dashboard contract OK')
PY
```

Expected: FAIL with `FileNotFoundError`.

- [x] **Step 2: Create the dedicated dashboard**

Create a `v1/ConfigMap` named `dashboard-openbank-error-model` in namespace `observability`, labelled `grafana_dashboard: "1"`, with key `openbank-error-model.json`. Its JSON has `uid: openbank-error-model`, title `OpenBank — Error Model Phase C`, schemaVersion 39, a Prometheus datasource variable, and exactly these four panels:

1. A full-width text panel whose Markdown says: `No series means not measured, not zero. Do not flip a service until its raw counter series and every concrete thrown class have been reviewed.`
2. `Generic JDK firing rate by concrete class`, querying `sum by (service, mapped, thrown, status) (openbank:api_generic_exception_mapper_fired:rate5m)` with legend `{{service}} {{mapped}} / {{thrown}} / {{status}}`.
3. `Generic JDK firings — 1h increase`, querying `sum by (service, mapped, thrown, status) (increase(openbank_api_generic_exception_mapper_fired_total[1h]))` with the same legend.
4. A stat panel `Services with raw generic-mapper series`, querying `count by (service) (openbank_api_generic_exception_mapper_fired_total)` and using an instant target.

Use unique panel IDs 1–4, non-overlapping grid positions, `${datasource}` for every Prometheus target, and no baseline exception or hand-written `openbank_*` metric other than the two declared above.

- [x] **Step 3: Validate dashboard structure and emitted metrics**

Run the Step-1 Python assertion again, then:

```bash
python3 .github/scripts/check-dashboard-metric-emitted.py --enforce
bash .github/scripts/check-duplicate-yaml-keys.sh
```

Expected: dashboard contract OK, no unemitted metric finding, and no duplicate YAML key.

- [x] **Step 4: Run clean runtime and observability verification**

Run:

```bash
./gradlew :openbank-libs-runtime:build --rerun-tasks \
  :openbank-libs-runtime:ktlintCheck :openbank-libs-runtime:detekt
./gradlew :openbank-notification-service:test \
  --tests '*GenericJdkMapperDemotionIT' --tests '*DomainExceptionMapperIT'
bash openbank-infra/tests/promtool/run.sh \
  openbank-infra/tests/promtool/error_model_recording_test.yaml
python3 .github/scripts/check-dashboard-metric-emitted.py --enforce
bash .github/scripts/check-duplicate-yaml-keys.sh
git diff --check
```

Expected: BUILD SUCCESSFUL, both real-HTTP profiles PASS, promtool PASS, no metric/YAML/diff finding. Inspect test XML for failures and unexpectedly skipped new tests rather than trusting console noise.

- [x] **Step 5: Mark completed steps and commit the dashboard plus plan**

Set every completed checkbox in this plan to `[x]` only after its own command passed. Then:

```bash
git add openbank-infra/gitops/components/observability/dashboard-openbank-error-model.yaml \
  docs/superpowers/plans/2026-11-28-kernel-error-model-phase-c-foundation.md
git commit -s -S -m "feat(infra): add generic mapper triage dashboard"
```

- [x] **Step 6: Publish the PR without enabling auto-merge**

Push `feat/libs-kernel-error-model-phase-c`, open a PR from the repository template with `Refs #11610`, and state explicitly that no service is flipped and no live counter has been read. Verify the PR body, head SHA, valid commit signatures, and path-scoped CI. Run the full gate manifest with the real PR number/body and current merge base; classify any environment-only unresolved input rather than calling it a pass.

- [x] **Step 7: Review CI and merge only with owner authorization**

Wait for the actual required checks, inspect any failure rather than retrying blindly, and report the PR URL and verification evidence. Do not enable auto-merge until the owner explicitly approves merging this PR.

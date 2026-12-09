// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

plugins {
    id("openbank.quarkus-service")
}

dependencies {
    implementation(libs.quarkus.opentelemetry)

    // Customer session is a Keycloak JWT arriving via the customer edge (ADR-0065).
    // Downstream tool calls run as the scoped customer via on-behalf-of token exchange
    // (ADR-0089 D5). REST clients reuse the new reactive client's OIDC filter.
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)

    implementation(libs.quarkus.smallrye.fault.tolerance)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson3.module.kotlin)
    implementation(libs.quarkus.redis.client)
    // copilot conversation memory T1 (#3710): durable conversation history (Postgres, #3710).
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    // PARTY_ERASED consumer — GDPR Art. 17 erasure of conversation history (#3870).
    implementation(libs.quarkus.smallrye.kafka)
    // Retention sweep that hard-deletes past-expires_at conversations (#3870).
    implementation(libs.quarkus.scheduler)

    // Shared runtime plumbing: model gateway seam (ADR-0031), OPA authz (ADR-0034),
    // feature flags (ADR-0067), AI-attributed audit (ADR-0031 D5).
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))

    testImplementation(libs.mockk)
    // #14525: @TestSecurity for the authenticated error-body conformance cases.
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    // The custom pgvector lifecycle resources emit the same secret-free runtime evidence as the
    // shared Testcontainers kit; this remains strictly on the test classpath.
    testImplementation(project(":openbank-libs-testing"))
    // Consumer-driven contract with customer-edge (ADR-0063, issue #2322).
    testImplementation(libs.pact.consumer)
    // Restored Pact consumers use the external Jackson 2 API.
    testImplementation(libs.jackson2.module.kotlin)
}

// Package the live ADR-0148 registry prompts onto the classpath (mirrors openbank-agent-service's
// identical processResources block) — currently just customer-copilot/style.v1, the git-registered
// baseline (ADR-0285 D5). This copy is derived from
// openbank-libs/governance/prompts/ — never hand-edit it here.
tasks.named<Copy>("processResources") {
    from(rootProject.file("openbank-libs/governance/prompts/customer-copilot")) {
        include("style.v1.md")
        into("governance-prompts/customer-copilot")
    }
}

// Pact: write generated pact files to the shared pacts/ dir at the repo root (git-pact, ADR-0063).
// NOTE: must be set on the test JVM fork, not the Gradle daemon (System.setProperty would not propagate).
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

kover {
    reports {
        verify {
            rule {
                bound {
                    // Ratchet floor (ADR-0020, sweep #466): measured 46.8% (597/1275) LINE at introduction,
                    // ~5 pt headroom, raise-only from here.
                    minValue = 41
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// The trace-contract IT boots its own Quarkus app under a distinct test profile; at the default
// heap the test fork died with OutOfMemoryError (Gradle Test Executor failure, measured on this
// branch). Per-module, as statement-service and kyb-service do: nothing measures test heap
// fleet-wide.
tasks.test {
    maxHeapSize = "2g"
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
    // Inline version (not the shared catalog) so enabling mutation testing stays path-scoped to
    // this service and does not trigger a fleet-wide rebuild. 1.19.0 supports Gradle 9.
    id("info.solidsoft.pitest") version "1.19.0"
}

// ADR-0388: the trace-contract IT boots a second Quarkus app in the test fork; on the Gradle
// default ~512 MiB heap that OOMed fleet-wide (2026-11-18). Statement-service convention (#16805).
tasks.test {
    maxHeapSize = "2g"
}

dependencies {
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    // Valkey-backed per-requester rate limit (ADR-0132 shape). Not throughput management: VoP is
    // a name oracle by construction, so the rate is the enumeration control (threat model §4.1).
    // Shared, not in-process — a local counter gives an attacker limit x replicas.
    implementation(libs.quarkus.redis.client)
    // ADR-0171 §4: the payee name lives two hops away — account-service (IBAN -> partyId) then
    // party-service (partyId -> legal/trading name). account-service holds no holder name at all.
    // The oidc-client filter mints the openbank-services M2M token both hops require.
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    // #13169: the account-service operations and DTOs are generated from its openapi.yaml (ADR-0319).
    implementation(project(":openbank-client-account"))
    testImplementation(libs.mockk)
    // @TestSecurity: VopRateLimitHttpIT drives a real authenticated request through the filter.
    testImplementation(libs.quarkus.test.security)
    // @OidcSecurity: a verified customer-edge token, which the per-customer limit depends on.
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(project(":openbank-libs-testing"))
    // Consumer-driven contract test (ADR-0063, issue #2255 dimension C3): vop is a real consumer of
    // party-service's GET /api/v1/parties/{id} — hop 2 of the ADR-0171 §4 name resolution.
    testImplementation(libs.pact.consumer)
    // Replay of customer-edge's payee verification contract (#15759).
    testImplementation(libs.pact.provider)
}

kover {
    reports {
        verify {
            rule {
                bound {
                    // Ratchet floor (ADR-0020). Set from the measured value at introduction with
                    // ~5pt headroom; raise-only from here.
                    minValue = 55
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: write the generated consumer contract into the repo-root pacts/ dir (git-pact, ADR-0063) so
// the provider replays it from its own pact loader with no broker in the loop. The consumer test
// rewrites the file on every run and the result is committed; pact-drift-check.yml fails the build
// if the committed JSON and a fresh regeneration diverge.
// NOTE: must be set on the test JVM fork, not the Gradle daemon (System.setProperty would not
// propagate). The pactbroker.* keys are forwarded so `_service-ci.yml`'s publish step behaves the
// same way here as in every other consumer module.
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

// Mutation testing (ADR-0063 / ADR-0030 D3).
// VopNameMatchPolicy is a three-band decision with bounded Levenshtein, token/initial and
// legal-form rules — the same "substantive domain decision logic" criterion that put
// sanctions-service on the list (rules.yaml: coverage.money_path_depth). 21 branch sites.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.vop.domain.*")
    targetTests = setOf("com.openbank.vop.domain.*", "com.openbank.vop.usecase.*")
    // Advisory (ADR-0063): pitest.yml reports the score; the Gradle task itself must not
    // fail the run, so the threshold is 0. The workflow owns the 70% check.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.vop.domain.*Kt")
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
    // Inline version (not the shared catalog) so enabling mutation testing stays path-scoped to
    // this service and does not trigger a fleet-wide rebuild. 1.19.0 supports Gradle 9.
    id("info.solidsoft.pitest") version "1.19.0"
}

dependencies {
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.opentelemetry)
    // ADR-0281: service bearer token on the outbound net-settlement journal post to ledger-service.
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.redis.client)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.cache)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    implementation(libs.quarkus.scheduler)
    // TraceContract: assert the observable distributed shape of a real operation (Test Intelligence
    // `trace` evidence) without exporting trace ids, attribute values or payloads.
    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.mockk)
    // Per-job isolated test infra (issue #578): real Postgres + Redpanda + Valkey per test JVM.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.redpanda)
    // Consumer-driven contract for this service's outbound money-path call (issue #8345).
    testImplementation(libs.pact.consumer)
    // Provider-side pact verification for the agent's read tools over this service's API.
    testImplementation(libs.pact.provider)
}

kover {
    reports {
        filters {
            excludes {
                annotatedBy("jakarta.ws.rs.Path")
                annotatedBy("io.quarkus.runtime.annotations.RegisterForReflection")
            }
        }
        verify {
            rule {
                bound {
                    // Ratchet floor at measured LINE coverage (65.2%) minus headroom, with the
                    // @Path / @RegisterForReflection excludes. No-regression baseline; raise as
                    // tests land. (#1130 follow-up — gate enabled below.)
                    minValue = 58
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

tasks.withType<Test> {
    // Gradle's default 512m test heap, the same limit account-service and eight other modules
    // raised for the same reason. clearing boots Quarkus for several @QuarkusTest classes alongside
    // Testcontainers (Postgres + Redpanda), and adding the Pact consumer runtime (#8345) tipped the
    // forked JVM over: OutOfMemoryError across the HTTP, Kafka and OTel threads, surfacing as a
    // read timeout in ClearingTraceContractIT and a 45-minute CI cancellation. Measured locally:
    // the full suite OOMs on this branch at 512m and is green on main without the Pact runtime.
    maxHeapSize = "2g"
}

// Mutation testing on the money-path domain (ADR-0063 / ADR-0030 D3). Weekly + manual via
// pitest.yml, advisory — never a per-PR gate. info.solidsoft.pitest 1.19.0 supports Gradle 9.
//
// clearing's domain is data models (ClearingModels / ReconciliationReport — 1 measured
// branch site), the thin-domain exclusion it carried until the 2026-12-10 Test Intelligence
// evidence-gap closure; it enters the matrix with the rest of the fleet so the EXCLUDED
// list in check-pitest-money-path-coverage.py can shrink to empty.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.clearing.domain.model.*")
    // PIT's `*` glob does NOT cross package boundaries: the domain tests live in
    // domain.model, the use-case tests in application.usecase — each listed explicitly
    // (swift-service's note; sepa-payment's flat layout needed only two).
    targetTests = setOf(
        "com.openbank.clearing.domain.model.*",
        "com.openbank.clearing.application.usecase.*",
    )
    // Advisory (ADR-0063): pitest.yml reports the score; the Gradle task itself must not
    // fail the run, so the threshold is 0. Raise to block later.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.clearing.domain.model.*Kt")
}

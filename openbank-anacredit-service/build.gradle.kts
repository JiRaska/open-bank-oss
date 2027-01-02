// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
}

// Consumer contracts share this test helper without compiling the full test suite.
kotlin.sourceSets.named("consumerPactTest") {
    kotlin.include("com/openbank/anacredit/contract/SourcePactSupport.kt")
}

// ADR-0388: the trace-contract IT boots a second Quarkus app in the test fork; on the Gradle
// default ~512 MiB heap that OOMed fleet-wide (2026-11-18). Statement-service convention (#16805).
tasks.test {
    maxHeapSize = "2g"
}

dependencies {
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)

    // Reads of lending's loan book, the debtor's type and the CNB fixing (#9890).
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.scheduler)

    // Loan stage-changed event ingestion (ADR-0037 follow-up, issue #638): the projection is
    // anacredit-service's first persisted state, scoped narrowly to `loan_stage_projection` — the
    // existing CreditExposure feed stays in-memory in this increment.
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)

    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))

    // Persistence: reactive Panache + Postgres + Flyway, the fleet standard (ADR-0037 v2, mirrors
    // openbank-product-catalog). openbank-libs is reactive, so a blocking ORM cannot index its
    // entities — the Mutiny results are bridged to the suspend repository port.
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.jdbc.postgresql) // Flyway runs migrations over JDBC
    implementation(libs.quarkus.flyway)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.mockk)
    // Consumer contract for the loan.stage_changed message from openbank-lending-service
    // (LendingPactConsumerTest, ADR-0063 git-pact).
    testImplementation(libs.pact.consumer)
    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.redpanda)
}

kover {
    reports {
        verify {
            rule {
                bound {
                    // Ratchet floor (ADR-0020, sweep #466): measured 94.3% (183/194) LINE at introduction,
                    // ~5 pt headroom, raise-only from here.
                    minValue = 89
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

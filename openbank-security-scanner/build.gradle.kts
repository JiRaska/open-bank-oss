// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
}

// ADR-0388: the trace-contract IT boots a second Quarkus app in the test fork; on the Gradle
// default ~512 MiB heap that OOMed fleet-wide (2026-11-18). Statement-service convention (#16805).
tasks.test {
    maxHeapSize = "2g"
}

dependencies {
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.scheduler)
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.kotlinx.coroutines.core)
    // Needed once the REST layer has suspend methods over a reactive Panache repository
    // (the ICT incident register, #4728) — mirrors consent/lending, which have the same shape.
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation(project(":openbank-libs"))
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.mockk)
    // IctIncidentDurabilityIT drives the real REST endpoints against a real Postgres: the row it
    // asserts is the whole point of #4728, and a mocked repository cannot show one.
    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
    // ADR-0063 git-pact for the Admin UI Security screen: the Admin UI PactJS consumer test
    // drives the production BFF handlers and declares the read-only HTTP shape; this module's
    // provider replay verifies pacts/ naming openbank-security-scanner as provider.
    testImplementation(libs.pact.consumer)
    testImplementation(libs.pact.provider)
}

// The consumerPactTest source set (build-logic convention) includes only **/*PactConsumerTest.kt
// from src/test — the shared fixtures file must be included explicitly, same pattern as
// customer-edge / pension-service / delegation-service.
kotlin.sourceSets.named("consumerPactTest") {
    kotlin.include("com/openbank/securityscanner/contract/SecurityScannerPactFixtures.kt")
}

// Coverage floor (ADR-0020, ratchet-only — sweep #466: this module previously had NO
// koverVerify gate at all). Floor = measured LINE coverage at introduction minus ~5 pt
// headroom; raise-only from here. Same excludes rationale as ledger/billing: thin REST
// adapters are covered by API ITs, reflection DTOs are data holders.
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
                    // CI measured 94.76% LINE on 2026-09-29 after the outbox change.
                    // Keep the floor two points below the truncated measurement (was 15).
                    minValue = 92
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

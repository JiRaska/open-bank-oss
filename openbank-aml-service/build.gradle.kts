// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
}

tasks.test {
    // Quarkus and Testcontainers exhaust the default 512 MiB heap in the v2 outbox IT suite.
    maxHeapSize = "2g"
}

dependencies {
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.redis.client)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.cache)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson3.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation(project(":openbank-libs-domain"))
    // ADR-0353: the financial-crime published language, declared once for producers and rails.
    implementation(project(":openbank-libs-fincrime"))
    implementation(project(":openbank-libs-runtime"))
    implementation(libs.quarkus.scheduler)
    // #3413: account -> party lookup for the resolution sweep (sweep-only; never on the
    // case-creation path, so account-service being down can never lose an AML case).
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    // #13169: the account-service operations and DTOs are generated from its openapi.yaml (ADR-0319).
    implementation(project(":openbank-client-account"))
    testImplementation(libs.mockk)
    testImplementation(libs.smallrye.reactive.messaging.inmemory)

    // CI infra sweep (#578): isolated PostgreSQL + Valkey(Redis) per test JVM.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    // ADR-0371: the monitoring intake IT proves the dead-letter path against a real broker.
    testImplementation(libs.testcontainers.redpanda)

    // Shared authz conformance kit (issue #467) — AmlCaseSecurityTest pilot migration.
    testImplementation(project(":openbank-libs-testing"))

    // Pact provider verification (issue #2255, C3): fx-service is a consumer of
    // POST /api/v1/aml/cases. @TestSecurity supplies the operator role Pact replays with.
    testImplementation(libs.pact.provider)
    // Pact consumer: AmlAccountOwnershipPactConsumerTest pins the party-resolution read
    // against account-service (GET /api/v1/accounts/{id}, issue #3413 sweep).
    testImplementation(libs.pact.consumer)
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
}

// Pact: replay the committed git-pact contracts (ADR-0063) and forward broker config when CI
// supplies it, so a later broker migration needs no build change here.
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

kover {
    reports {
        verify {
            rule {
                bound {
                    // Ratchet floor (ADR-0020, sweep #466): measured 41.3% (228/552) LINE at introduction,
                    // ~5 pt headroom, raise-only from here.
                    minValue = 36
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

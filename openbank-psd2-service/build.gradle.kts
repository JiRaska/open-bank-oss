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
    implementation(libs.quarkus.opentelemetry)
    // Outbound M2M bearer for the consent-service REST client (issue #1500) — oidc-client
    // client_credentials on openbank-services, attached by OidcClientRequestReactiveFilter.
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.redis.client)
    implementation("io.quarkus:quarkus-scheduler")
    implementation("io.quarkus:quarkus-hibernate-reactive-panache-kotlin")
    // Hibernate Reactive needs the Vert.x reactive Postgres driver at runtime; Flyway (over the
    // blocking JDBC driver) runs the V1/V2 migrations on boot. Without these the service has Panache
    // entities + migrations but no SQL client — it builds and unit-tests green (no boot-time DB) but
    // CrashLoops in-cluster with "No reactive SQL client implementation". Mirrors dispute-service.
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)

    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    // ADR-0319: clients GENERATED from the providers' own openapi.yaml (AIS account, balance and
    // transaction reads).
    implementation(project(":openbank-client-account"))
    implementation(project(":openbank-client-transaction"))

    testImplementation(libs.mockk)
    // Boot smoke-test (Psd2BootSmokeIT): per-job Testcontainers Postgres + Valkey and the
    // in-memory Kafka connector, so a real Quarkus boot + Flyway runs in CI (issue #578).
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(project(":openbank-libs-testing"))
    // Consumer-driven contract test (ADR-0063, issue #2255 dimension C3): psd2 is a real consumer of
    // tpp-registry's eIDAS licence gate, GET /api/v1/tpp-registry/check.
    testImplementation(libs.pact.consumer)
}

kover {
    reports {
        verify {
            rule {
                bound {
                    minValue = 75
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: write the generated consumer contract into the repo-root pacts/ dir (git-pact, ADR-0063) so
// the provider replays it from @PactFolder("../pacts") with no broker in the loop. The consumer test
// rewrites the file on every run and the result is committed; pact-drift-check.yml fails the build
// if the committed JSON and a fresh regeneration diverge.
// NOTE: must be set on the test JVM fork, not the Gradle daemon (System.setProperty would not
// propagate). The pactbroker.* keys are forwarded so CI's publish step behaves as it does elsewhere.
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

// Forked test JVM heap. With PisIdempotencyFingerprintIT's profile this module boots Quarkus once
// more, and the default 512m test heap then dies with OutOfMemoryError mid-suite (locally, and in CI
// as a hung executor cancelled at the job timeout). Same per-module override as account-service;
// see its comment for why this is not a fleet default.
tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
}

// Mutation testing on the money-path domain (ADR-0063 / ADR-0030 D3). Weekly + manual via
// pitest.yml, advisory — never a per-PR gate. info.solidsoft.pitest 1.19.0 supports Gradle 9.
//
// Mutate the domain invariants together with the actual payment-initiation decisions: product
// dispatch, consent gates, CZK normalisation and Czech payment-symbol validation.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf(
        "com.openbank.psd2.domain.model.*",
        "com.openbank.psd2.application.usecase.PaymentInitiationService*",
        "com.openbank.psd2.application.usecase.DomesticCzCurrency*",
        "com.openbank.psd2.application.usecase.Psd2ServicesKt*",
    )
    // No domain/ test dir exists; select only the use-case unit suites exercising the models'
    // invariants, rather than a root-package glob that also crosses into Quarkus suites.
    targetTests = setOf("com.openbank.psd2.application.usecase.*")
    // Advisory (ADR-0063): pitest.yml reports the score; the Gradle task itself must not
    // fail the run, so the threshold is 0. Raise to block later.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.psd2.domain.model.*Kt")
}

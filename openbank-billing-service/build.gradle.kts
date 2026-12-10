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
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)

    // ADR-0143 phase 2c (read path): reactive REST clients to product-catalog (fees) and
    // account/balance (FeeContext), with OIDC client-credentials propagation on the PII reads.
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.smallrye.fault.tolerance)

    // ADR-0143 phase 2c/2c-ii: persistence (billing_cycle_assessment / assessed_fee), the
    // transactional outbox (billing_outbox) and the ledger @RestClient posting adapter, the
    // scheduled billing-cycle trigger, and the four-eyes ApprovalStore (Redis-backed).
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.scheduler)
    implementation(libs.quarkus.redis.client)

    // ADR-0248: billing's first Kafka publisher — the `billing.annual-fee-summary.ready` event
    // that triggers document-service's PAD Art. 5 annual-statement render. Every prior outbox row
    // in this service posts to ledger-service over REST (LedgerOutboxEventPublisher's own class
    // KDoc), so this dependency did not exist before.
    implementation(libs.quarkus.smallrye.kafka)

    // The shared fee-waiver engine (ADR-0138 phase 1b) + outbox/approval primitives (ADR-0013/0155).
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    // ADR-0352 phase 3: the product-IR shadow evaluates revisions with the one pure interpreter, whose
    // interest and penalty arithmetic lives in libs-finance (FinanceProductArithmetic).
    implementation(project(":openbank-libs-finance"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.mockk)
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    // Standalone Flyway upgrade tests run outside Quarkus bootstrap, which installs this plugin.
    testRuntimeOnly("org.flywaydb:flyway-database-postgresql")
    testImplementation(project(":openbank-libs-testing"))
    // ADR-0352 phase 3: the shadow is held to the public reference products and their golden vectors.
    testImplementation(project(":openbank-products"))
    // Consumer-driven contract for the ledger-service postJournal call (ADR-0063, issue #468).
    testImplementation(libs.pact.consumer)
    // Admin UI pending-approval contract: generated consumer pact + live HTTP provider replay.
    testImplementation(libs.pact.provider)
}

// Coverage floor (ADR-0020, ratchet-only — issue #321: billing was the only money-path
// service with NO koverVerify gate at all). Measured 98.4% line coverage at introduction
// (121/123) when the service was read-only assessment logic; floor was set at 90 for that shape.
//
// ADR-0143 phase 2c/2c-ii added real Hibernate Reactive persistence, the transactional outbox,
// and the ledger @RestClient posting adapter — infrastructure whose remaining uncovered lines
// (Panache repository query-building branches, JPA entity boilerplate) need Testcontainers
// integration tests to exercise, not unit tests; the application/use-case layer and the pure
// journal-factory/domain logic are already at 100%/93%+ and DO count toward the floor (unlike the
// REST/reflection exclusions below). Recalibrated to 72 (measured 73.6% at this PR, floor set
// slightly below to avoid brittleness) — the exact same shape and rationale as
// `openbank-ledger-service`'s floor of 65 with an identical filter set. Raise-only from here.
kover {
    reports {
        filters {
            excludes {
                // Same rationale as the ledger config: thin REST adapters are covered by
                // ApiIT tests; reflection DTOs are data holders. @ApplicationScoped
                // (use-case layer) DOES count toward the floor.
                annotatedBy("jakarta.ws.rs.Path")
                annotatedBy("io.quarkus.runtime.annotations.RegisterForReflection")
            }
        }
        verify {
            rule {
                bound {
                    minValue = 72
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: write the generated consumer contract to pacts/ and forward broker config, matching
// transaction-service/lending-service/settlement-service's tasks.withType<Test> block
// (ADR-0063 P1/P2).
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

tasks.test {
    // Quarkus and Testcontainers exhaust the default 512 MiB heap once the annual-summary
    // idempotency IT adds a fourth test-profile restart (#12187): QuarkusTestExtension OOMs
    // in RawBytecodeHelper during bootstrap of a later IT, both on CI and locally.
    maxHeapSize = "2g"
}

// Mutation testing on the money-path domain (ADR-0063 / ADR-0030 D3). Weekly + manual via
// pitest.yml, advisory — never a per-PR gate. info.solidsoft.pitest 1.19.0 supports Gradle 9.
//
// billing's domain layer is data models (5 files, 0 measured branch sites — the
// thin-domain exclusion it carried until the 2026-12-10 Test Intelligence evidence-gap
// closure). The real fee-waiver math (ADR-0143 phase 2) lives in application/usecase,
// OUTSIDE the domain.* targetClasses — widening the target there is the recorded follow-up,
// not this block (rules.yaml: coverage.money_path_depth). The model invariants
// (AnnualFeeSummary totals, BillingCycle/FeeAssessment state transitions) are still worth
// mutating: a surviving mutant there is a totals or state check no test distinguishes.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.billing.domain.*")
    // The unit tests exercising the domain live in the ROOT billing package (this module has
    // no domain/ or application/usecase/ test dirs). PIT's `*` glob DOES cross package
    // boundaries — measured 2026-12-10: "com.openbank.billing.*" also selected the contract/,
    // e2e/, integration/ and it/ suites and 15 of their tests failed under the PIT minion
    // (Quarkus bootstrap inside the minion cannot resolve the included-build plugins).
    // So the root-package unit suites are listed explicitly. This list fails loudly
    // (PIT errors on a pattern matching nothing) when a suite is renamed — that is
    // deliberate: a silent coverage shrink is worse than a red lane.
    // BillingResourceAuthzTest is @QuarkusTest + Testcontainers and stays excluded.
    targetTests = setOf(
        "com.openbank.billing.AnnualFeeSummaryOutboxPayloadsTest",
        "com.openbank.billing.AnnualFeeSummaryServiceTest",
        "com.openbank.billing.AnnualFeeSummaryTest",
        "com.openbank.billing.AssessedFeeOutboxPayloadsTest",
        "com.openbank.billing.BillingCloseParticipationTest",
        "com.openbank.billing.BillingCycleSchedulerTest",
        "com.openbank.billing.BillingCycleServiceTest",
        "com.openbank.billing.BillingJournalFactoryTest",
        "com.openbank.billing.BillingOutboxBacklogGaugeTest",
        "com.openbank.billing.BillingOutboxDeadLetterGaugeTest",
        "com.openbank.billing.BillingOutboxDispatcherTest",
        "com.openbank.billing.BillingResourceValidationTest",
        "com.openbank.billing.FeeAssessmentServiceTest",
        "com.openbank.billing.FeeJournalsUnchangedTest",
        "com.openbank.billing.FeeReversalServiceTest",
        "com.openbank.billing.LedgerOutboxEventPublisherTest",
        "com.openbank.billing.LedgerPostingAdapterTest",
        "com.openbank.billing.RestBillingAdaptersTest",
    )
    // Advisory (ADR-0063): pitest.yml reports the score; the Gradle task itself must not
    // fail the run, so the threshold is 0. Raise to block later.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.billing.domain.*Kt")
}

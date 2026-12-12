// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
    // Inline version (not the shared catalog) so enabling mutation testing stays path-scoped to
    // this service and does not trigger a fleet-wide rebuild. 1.19.0 supports Gradle 9.
    id("info.solidsoft.pitest") version "1.19.0"
}

kotlin.sourceSets.named("consumerPactTest") {
    kotlin.include("com/openbank/pension/infrastructure/fund/InMemoryFundOrderPlans.kt")
}

dependencies {
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.opentelemetry)
    // ADR-0334 S8: FundAdministrationPort -> pension-fund-service over REST, with pension-service's
    // OWN client-credentials token (Keycloak client openbank-pension, ROLE_API only).
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    // ADR-0334 S3: monthly incentive claim run + subscription sweep.
    implementation(libs.quarkus.scheduler)
    // #12378: domestic-payment status events -> payout settlement (DLQ-wired consumer).
    // #12379: participant notices onto notification-service's request topic.
    implementation(libs.quarkus.smallrye.kafka)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson3.module.kotlin)

    // Onboarding/transfer (S2) and exit (S5) workflows: shared TemporalConfig + client producer (ADR-0209 D1).
    implementation(project(":openbank-libs-temporal"))
    implementation("io.temporal:temporal-sdk:1.25.1")
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))

    testImplementation("io.temporal:temporal-testing:1.25.1")
    testImplementation("io.grpc:grpc-inprocess:1.68.1")
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
    testImplementation(libs.quarkus.test.security)
    // Provider replay classes remain in src/test/kotlin and compile with the test source set.
    testImplementation(libs.pact.provider)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation(libs.mockk)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(project(":openbank-libs-testing"))
    // Temporal payload conversion remains on Jackson 2.
    testImplementation(libs.jackson2.module.kotlin)
    // Consumer pacts for the sca/party/account identity checks (#12377), written to pacts/.
    // #12379: consumer pact for the document-service render call (ADR-0063 P2).
    testImplementation(libs.pact.consumer)
    testImplementation(libs.wiremock.standalone)
    // RepinCzDpsV1MigrationTest drives Flyway directly (target V11, then V12) against a real Postgres.
    testRuntimeOnly("org.flywaydb:flyway-database-postgresql")
}

kover {
    currentProject {
        instrumentation {
            // Keep service coverage probes; dependency bytecode is outside this report.
            includedClasses.add("com.openbank.pension.*")
        }
    }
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
                    // The aggregate, pack evaluation and the use case are unit-tested; REST and
                    // persistence are covered by the integration test. Ratchet moves UP only
                    // (ADR-0020) — set from the first green run, never lowered.
                    minValue = 50
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    // ADR-0334 S8: the integrated module boots Quarkus once per distinct test profile (the journey
    // E2E, the cron IT and the Pact replays each bring one), and every boot holds an in-process
    // Temporal test server; at the default heap the executor died with OutOfMemoryError (exit 134)
    // and every class after it simply never reported. Same per-module override as account-service.
    maxHeapSize = "2g"
}

// The repeatable demo reuses the journey suite in a fresh test JVM/database per synthetic company.
// No production setting or normal test default is changed.
tasks.named<Test>("test") {
    // PensionOpaActionInventoryTest reads the policy test outside this module; declare it, or a
    // rego-only edit leaves :test UP-TO-DATE and the inventory check never re-runs locally.
    inputs.file(rootProject.file("openbank-infra/gitops/components/pension/pension_rest_ext_test.rego"))
        .withPropertyName("pensionRegoTest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The cross-service journey builds and launches a second Quarkus application separately.
    exclude("**/DipPublishedCatalogJourneyIT.class")
    providers.gradleProperty("pensionDemoCompany").orNull?.let {
        systemProperty("pension.demo.company", it)
    }
}

val dipCrossServiceIT = tasks.register<Test>("dipCrossServiceIT") {
    description = "Verify real product-catalog publication is consumed by pension suitability over HTTP"
    group = "verification"
    dependsOn(tasks.named("testClasses"), ":openbank-product-catalog:quarkusBuild")
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter.includeTestsMatching("*DipPublishedCatalogJourneyIT")
    systemProperty(
        "openbank.test.catalog.runner",
        project(":openbank-product-catalog").layout.buildDirectory
            .file("quarkus-app/quarkus-run.jar").get().asFile.absolutePath,
    )
    systemProperty(
        "openbank.test.dip.fixture",
        project(":openbank-product-catalog").file(
            "src/main/resources/catalog-seeds/retirement/cz-illustrative-offerings.json",
        ).absolutePath,
    )
    systemProperty(
        "openbank.test.keycloak-dockerfile",
        rootProject.file("openbank-infra/docker/keycloak/Dockerfile").absolutePath,
    )
}

tasks.named("check") { dependsOn(dipCrossServiceIT) }

// Mutation testing on the money-path domain (ADR-0063 / ADR-0030 D3). Weekly + manual via
// pitest.yml, advisory, never a per-PR gate. Why this service: it is money-path and its domain is
// substantive by the pitest.yml measure, 392 branch sites across 31 domain files, so a surviving mutant is a contribution, annuity or exit amount nobody asserted.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.pension.domain.*")
    // Domain behaviour is also specified by the feature-oriented unit suites. Restricting this
    // filter to package name alone reported their mutants as NO_COVERAGE even though the normal
    // test task executed them. Keep Quarkus, Pact, migration and infrastructure suites out: PIT
    // needs the fast, isolated tests, while those suites remain part of the ordinary test gate.
    targetTests = setOf(
        "com.openbank.pension.domain.*",
        "com.openbank.pension.application.*",
        "com.openbank.pension.onboarding.*",
        "com.openbank.pension.maintenance.*",
        "com.openbank.pension.statecontribution.*",
        "com.openbank.pension.funding.*",
        "com.openbank.pension.valuation.*",
        "com.openbank.pension.reporting.*",
    )
    // Advisory (ADR-0063): pitest.yml reports the score and warns below 70%; the Gradle task itself
    // must not fail the run, so the threshold is 0 until the score is measured and sustained.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.pension.domain.*Kt")
}

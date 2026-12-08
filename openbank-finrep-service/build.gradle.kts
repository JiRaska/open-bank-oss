// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
}

dependencies {
    // The service now exports its own telemetry: the trace contract (FinrepTraceContractIT)
    // asserts the HTTP/DB spans an OTLP collector would receive, which requires the full
    // Quarkus OpenTelemetry extension (SDK + auto-instrumentation), not just the API the
    // SyntheticTaintClientFilter reads. Same dependency every other service in the fleet
    // with trace evidence carries.
    implementation(libs.quarkus.opentelemetry)
    implementation("io.opentelemetry:opentelemetry-api")
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)

    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    // Supervisory submission lifecycle: attempts + acknowledgements persisted (Flyway over JDBC,
    // reads/writes over the reactive client).
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.mockk)
    testImplementation(project(":openbank-libs-testing"))
    // Consumer-driven contract test for the ledger trial-balance call (ADR-0063, git-pact).
    // Consumer side only — finrep is not a Pact provider for anyone, so no libs.pact.provider.
    testImplementation(libs.pact.consumer)
}

// Pact: write generated pact files to the shared pacts/ dir at the repo root (git-pact, ADR-0063).
// The consumer test regenerates the file on every run; developers commit the result, and
// openbank-ledger-service's LedgerPactProviderVerificationTest (@PactFolder("../pacts")) replays it.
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
                    minValue = 75
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "1g"
}

// Offline pilot for ADR-0367. Runs the mapper in its own JVM without starting Quarkus.
tasks.register<JavaExec>("renderFrozenFinrep") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("com.openbank.finrep.infrastructure.batch.FrozenFinrepBatch")
    maxHeapSize = "192m"
}

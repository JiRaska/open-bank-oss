// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

plugins {
    id("openbank.quarkus-service")
}

dependencies {
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.scheduler)
    // Persistence: reactive Panache + Postgres + Flyway, the fleet standard (openbank-libs is built on
    // reactive Panache, so a service that depends on it must use reactive too — a blocking ORM cannot
    // index the libs reactive entities). The Uni results are bridged to the suspend ports via the
    // Mutiny↔coroutine adapter; the Temporal activities already run on a Vert.x duplicated context.
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.jdbc.postgresql) // Flyway runs migrations over JDBC
    implementation(libs.quarkus.flyway)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    // Shared TemporalConfig + TemporalClientProducer (ADR-0209 D1, #2572).
    implementation(project(":openbank-libs-temporal"))
    implementation("io.temporal:temporal-sdk:1.25.1")
    implementation(project(":openbank-libs"))
    // runOnSafeVertxContext: keeps every Temporal-activity continuation on the safe Vert.x context (#18759).
    implementation(project(":openbank-libs-runtime"))
    testImplementation("io.temporal:temporal-testing:1.25.1")
    testImplementation("io.grpc:grpc-inprocess:1.68.1")
    // Reuse the existing fleet contract validator version for POST response schema proofs.
    testImplementation("com.networknt:json-schema-validator:1.5.9")
    testImplementation(libs.mockk)
    testImplementation(libs.pact.provider)
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(project(":openbank-libs-testing"))
    // Executable, assertion-backed trace evidence for the detector boundary.
    testImplementation(project(":openbank-libs-testing"))
}

// Quarkus profiles and Pact replay share the test worker; size that worker explicitly.
// A heap exhaustion must fail the test task immediately instead of leaving it stalled.
tasks.withType<Test>().configureEach {
    maxHeapSize = "1g"
    jvmArgs("-XX:+ExitOnOutOfMemoryError")
}

// Package the ADR-0148 prompt registry onto the classpath so LlmDiagnosisAdapter loads its system
// prompts from the registered files (byte-for-byte, so the prompt_hash resolves) instead of an inline
// constant. The registry is the single source of truth (openbank-libs/governance/prompts/); this copy
// is derived — never hand-edit the packaged copy.
tasks.named<Copy>("processResources") {
    from(rootProject.file("openbank-libs/governance/prompts/devops-agent")) {
        include("*.md")
        into("governance-prompts/devops-agent")
    }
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
                    // Ratchet floor (ADR-0020, sweep #466): measured 24.3% (145/597) LINE at introduction,
                    // ~5 pt headroom, raise-only from here.
                    minValue = 77
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

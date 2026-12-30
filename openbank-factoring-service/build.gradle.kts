// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
    // Inline version, so enabling mutation testing stays scoped to this service.
    id("info.solidsoft.pitest") version "1.19.0"
}

dependencies {
    implementation(project(":openbank-libs-runtime"))
    implementation(project(":openbank-libs-temporal"))
    implementation(libs.temporal.sdk)
    implementation("io.quarkus:quarkus-hibernate-orm")
    // libs-runtime's shared entity hierarchy references these classes; reactive datasource stays off.
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.scheduler)
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation("io.quarkus:quarkus-oidc")
    implementation("io.quarkus:quarkus-smallrye-health")
    implementation("io.quarkus:quarkus-micrometer-registry-prometheus")
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)

    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation("io.quarkus:quarkus-junit5-mockito")
    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.mockk)
    testImplementation(libs.pact.consumer)
    testImplementation(libs.temporal.testing)
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
}

// Two test profiles start the application three times in one JVM; Gradle's default 512 MB runs out
// and the next test hangs instead of failing.
tasks.named<Test>("test") {
    maxHeapSize = "2g"
}

// Exercise the offline safety/evidence checks without launching sandbox services or downloading images.
val sandboxSettlementScriptTest by tasks.registering(Exec::class) {
    description = "Verify the factoring settlement evidence script offline"
    group = "verification"
    workingDir(projectDir)
    commandLine(
        "python3", "-B", "-m", "unittest", "discover", "-s", "src/test/scripts", "-p", "test_sandbox_e2e.py", "-v",
    )
}

tasks.check { dependsOn(sandboxSettlementScriptTest) }

kover {
    reports {
        verify {
            rule {
                bound {
                    minValue = 60
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Mutation testing (ADR-0063): the domain holds the advance, reserve and status rules.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.factoring.domain.*")
    targetTests = setOf("com.openbank.factoring.domain.*", "com.openbank.factoring.application.*")
    // Advisory: pitest.yml owns the threshold.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.factoring.domain.*Kt")
}

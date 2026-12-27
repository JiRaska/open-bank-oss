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
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.redis.client)
    implementation(libs.quarkus.mailer)
    implementation("io.quarkus:quarkus-scheduler")

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)

    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))

    // TraceContract: assert the observable distributed shape of a real operation (Test Intelligence
    // `trace` evidence) without exporting trace ids, attribute values or payloads.
    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation(libs.mockk)
    // Provider verification (ADR-0063 P2 Batch B): consent-service calls GET /api/v1/sca/challenges.
    testImplementation(libs.pact.provider)
    // Pact provider test uses Testcontainers for a real DB and Redis boot.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    // OlderImageFlywayHistoryIT runs Flyway outside Quarkus, whose bootstrap would install this plugin.
    testRuntimeOnly("org.flywaydb:flyway-database-postgresql")
    // sca-events-out Kafka emitter is switched to in-memory connector in tests.
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
    // Consumer-driven contract for this service's outbound money-path call (issue #8345).
    testImplementation(libs.pact.consumer)
}

tasks.test {
    // The party-register REST + OIDC clients (#10281 item 1) pushed the module suite past Gradle's
    // default test heap: with several Quarkus test profiles booted in one fork it died with
    // OutOfMemoryError mid-ScaServiceTest (measured twice, reproducible). Same 2 GiB override the
    // account/lending/delegation suites carry.
    maxHeapSize = "2g"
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
                    minValue = 82
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: forward broker config so the provider verification test can fetch and publish results.
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

// Mutation testing on the security-critical domain (ADR-0063 / ADR-0030 D3, issue #8349). Weekly +
// manual via pitest.yml, advisory — never a per-PR gate.
//
// Why this service is in scope while clearing/swift/lending are deliberately not: the exclusion in
// pitest.yml is about THIN domains (one model file, no branching worth mutating), not about
// money-path membership. Strong customer authentication (PSD2 RTS Art. 4/5): the challenge lifecycle decides whether an
// authentication succeeds, and the attempt counter is what makes brute force bounded. A surviving
// mutant there is an authentication check that never fires.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.sca.domain.*")
    targetTests = setOf("com.openbank.sca.domain.*", "com.openbank.sca.application.usecase.*")
    // Advisory (ADR-0063): pitest.yml reports the score and warns below 70%; the Gradle task itself
    // must not fail the run, so the threshold is 0 until the score is measured and sustained.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.sca.domain.*Kt")
}

abstract class ScaOpaImageArgument : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val imageFile: RegularFileProperty

    override fun asArguments(): Iterable<String> =
        listOf("-Dopenbank.test.sca-opa-image-file=${imageFile.get().asFile.absolutePath}")
}

// Keep the literal deployment edge for Services CI. Test fingerprints only the OPA image.
val scaDeployment = rootProject.file("openbank-infra/gitops/components/sca/sca-service.yaml")
val scaOpaImage = layout.buildDirectory.file("test-inputs/sca-opa-image.txt")
val resolveScaOpaImage = tasks.register<JavaExec>("resolveScaOpaImage") {
    classpath = sourceSets.test.get().runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
    mainClass.set("com.openbank.sca.it.ScaOpaImageProjectionKt")
    inputs.file(scaDeployment).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(scaOpaImage)
    args(scaDeployment.absolutePath, scaOpaImage.get().asFile.absolutePath)
}

// The complete suite boots several Quarkus profiles; the default 512m fork exhausted its heap
// during the trace-contract IT. Match the existing balance/account test budget, scoped here.
tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
    val keycloakDockerfile = rootProject.file("openbank-infra/docker/keycloak/Dockerfile")
    inputs.file(keycloakDockerfile).withPropertyName("scaKeycloakImage").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("openbank.test.keycloak-dockerfile", keycloakDockerfile.absolutePath)
    val realmTemplates = listOf("realm-template.json", "customers-realm-template.json")
        .map { rootProject.file("openbank-infra/gitops/components/keycloak/$it") }
    inputs.files(realmTemplates).withPropertyName("scaRealmTemplates").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("openbank.test.keycloak-templates", realmTemplates.first().parent)
    val approvalContract = rootProject.file("openbank-contracts/openbank-sca-service/asyncapi.yaml")
    inputs.file(approvalContract).withPropertyName("scaApprovalContract").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("openbank.test.sca-contract", approvalContract.absolutePath)
    val opaBundle = rootProject.file("openbank-infra/gitops/components/sca/sca-opa-bundle.yaml")
    inputs.file(opaBundle).withPropertyName("scaOpaBundle").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("openbank.test.opa-bundle", opaBundle.absolutePath)
    dependsOn(resolveScaOpaImage)
    jvmArgumentProviders.add(objects.newInstance<ScaOpaImageArgument>().apply { imageFile.set(scaOpaImage) })
}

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
    implementation(project(":openbank-libs-market"))
    implementation(project(":openbank-libs-restriction"))
    // o.s.r. s.304c(4) re-designation deadline: the shared ADR-0395 legal-deadline evaluator.
    implementation(project(":openbank-libs-legal"))
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.redis.client)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)

    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.scheduler)
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    // Product-IR onOpen shadow (ADR-0352 §9): the interpreter's arithmetic lives in libs-finance.
    implementation(project(":openbank-libs-finance"))
    // ADR-0319: transaction-service client GENERATED from its openapi.yaml.
    implementation(project(":openbank-client-transaction"))

    // TraceContract: assert the observable distributed shape of a real operation (Test Intelligence
    // `trace` evidence) without exporting trace ids, attribute values or payloads.
    testImplementation(project(":openbank-libs-testing"))
    // Shared country-pack conformance fixture (ADR-0380 C5).
    testImplementation(testFixtures(project(":openbank-libs-market")))
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation("io.quarkus:quarkus-junit5-mockito")
    testImplementation(libs.mockk)
    // Provider-side message Pact verification for the AccountCreated event (ADR-0063 P1).
    testImplementation(libs.pact.provider)
    // Consumer-driven message contract for the PARTY_CREATED event account consumes (ADR-0063 P1).
    testImplementation(libs.pact.consumer)
    // CI infra sweep (#578): isolated PostgreSQL + Redpanda + Valkey per test JVM.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    // Standalone Flyway upgrade tests run outside Quarkus bootstrap, which installs this plugin.
    testRuntimeOnly("org.flywaydb:flyway-database-postgresql")
    testImplementation(libs.testcontainers.redpanda)
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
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
                    // Coverage floor (ADR-0020, ratchet-only — issue #321 Q3 milestone).
                    // Measured 69.2% LINE coverage after adding unit tests for
                    // AccountService lifecycle/pockets, AuthorizationService, and
                    // AccountAuthorization (@Path / @RegisterForReflection excluded from
                    // the measurement, per the kover filter above). Floor raised 47 -> 65,
                    // a few points below measured so the gate isn't brittle to a single new
                    // branch in untested code; raise-only from here.
                    minValue = 65
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: write generated consumer contracts to the shared pacts/ dir at the repo root (git-pact).
// account-service is BOTH a consumer (PARTY_CREATED) and a provider (AccountCreated).
tasks.withType<Test> {
    // Gradle's default test-JVM heap is 512m, which no module in this fleet overrides. That was
    // survivable while account-service booted Quarkus once; it now has two @QuarkusTestProfile
    // classes (the outbox-claim IT and the savings-proposal expiry-scheduler IT), and each profile
    // forces its OWN Quarkus boot in the same forked JVM alongside Testcontainers. CI died with
    // `java.lang.OutOfMemoryError` inside QuarkusTestExtension, surfacing as a scheduler assertion
    // failure — the misleading part, because the test it names is a negative control that asserts
    // nothing happened.
    //
    // Deliberately per-module rather than a fleet default: nothing measures test heap anywhere, so
    // a global bump would be an unmeasured ratchet applied to 50 modules to fix one. If a second
    // module starts OOMing, that is the signal to raise it in build-logic and to count the Quarkus
    // boots per module rather than keep paying for them.
    //
    // 2g -> 3g with the onOpen shadow (ADR-0352 §9, #18618). At 2g the full :test died with
    // `Java heap space` in CI and locally. A -Xlog:gc run of the full suite at 3g (17 distinct test
    // profiles, G1, no full GC) showed the live set after concurrent marking climbing monotonically
    // from ~1.9G in the first minutes to ~2.7G near the end: memory retained across Quarkus boots,
    // not a transient spike. 3g is the ceiling for one boot. Profile classes run in
    // accountProfileTest, one class per JVM, so another profile does not require another heap raise
    // (#18722).
    maxHeapSize = "3g"

    // Pact rootDir + Pact Broker property forwarding centralised into
    // build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
    // (ADR-0250 Phase 2, issue #4414) — only the maxHeapSize override above is service-specific.
}

tasks.test {
    // AdminElevationBootTest starts the packaged application as its own process (ADR-0406 D5).
    dependsOn("quarkusBuild")
    systemProperty(
        "openbank.test.quarkus-run-jar",
        layout.buildDirectory.file("quarkus-app/quarkus-run.jar").get().asFile.absolutePath,
    )
}

// A @TestProfile boots its own Quarkus in the worker that runs it, and that classloader stays
// retained. Forking every test class released the heap and overran the 45-minute Services CI
// timeout. Only the profile classes leave the shared worker; each one gets a fresh JVM (#18722).
// Select the annotated class, not the filename. ProtectedAccountVerifiedNoticeIT is
// declared in ProtectedAccountApiIT.kt, and a filename scan left that profile boot
// in the shared worker.
fun profiledClasses(source: java.io.File): List<String> {
    val text = source.readText()
    val pkg = Regex("""(?m)^package\s+([\w.]+)""").find(text)?.groupValues?.get(1)
    val found = mutableListOf<String>()
    var pending = false
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.startsWith("@TestProfile")) {
            pending = true
            continue
        }
        if (!pending) continue
        // A multi-line @QuarkusTestResource continues on the next lines. Stay
        // pending until the annotated class, or that profile boot stays in the shared worker.
        val match =
            Regex(
                """^(?:(?:public|internal|private|protected|open|final|data|sealed|abstract)\s+)*class\s+(\w+)""",
            ).find(line)
        if (match != null) {
            val name = match.groupValues[1]
            found += if (pkg != null) "$pkg.$name" else name
            pending = false
        }
    }
    return found
}

val profiledTestClasses: List<String> =
    fileTree("src/test/kotlin") { include("**/*.kt") }
        .files
        .flatMap { source -> profiledClasses(source) }
        .distinct()
        .sorted()

tasks.named<Test>("test") {
    profiledTestClasses.forEach { fqcn ->
        filter.excludeTestsMatching(fqcn)
        filter.excludeTestsMatching("$fqcn\$*")
    }
}

val accountProfileTest =
    tasks.register<Test>("accountProfileTest") {
        description = "Runs @TestProfile account tests in a fresh JVM per class (#18722)."
        group = "verification"
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        // Each profile boot is about a minute and the classes share nothing: a fork has its own
        // JVM, its own containers and ephemeral ports. Two forks at a time keeps the task inside
        // the Services CI timeout; memory for two 3g workers fits the 16 GB hosted runner.
        maxParallelForks = 2
        forkEvery = 1
        filter.isFailOnNoMatchingTests = true
        profiledTestClasses.forEach { fqcn ->
            filter.includeTestsMatching(fqcn)
            filter.includeTestsMatching("$fqcn\$*")
        }
        doFirst {
            if (profiledTestClasses.isEmpty()) {
                throw GradleException("accountProfileTest found no @TestProfile classes")
            }
        }
    }

tasks.named("test") { dependsOn(accountProfileTest) }
tasks.named("check") { dependsOn(accountProfileTest) }

// Mutation testing on the money-path domain (ADR-0063 / ADR-0030 D3; fleet rollout #1266). Weekly +
// manual via pitest.yml, advisory — never a per-PR gate. info.solidsoft.pitest 1.19.0 supports Gradle 9.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.account.domain.*")
    targetTests = setOf("com.openbank.account.domain.*", "com.openbank.account.application.usecase.*")
    // Advisory for now (ADR-0063): the pitest.yml job reports the score and warns below 70%; the
    // Gradle task itself must not fail the run, so the threshold is 0. Raise to block later.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.account.domain.*Kt")
}

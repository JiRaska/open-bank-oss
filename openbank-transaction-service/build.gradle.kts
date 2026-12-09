// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import java.time.Duration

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
    implementation(libs.quarkus.scheduler)
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.oidc.client.reactive.filter)
    // Four-eyes ApprovalStore backing store (ADR-0155) — this service had no Redis client
    // before; wired onto the existing shared payments-namespace Redis instance (gitops).
    implementation(libs.quarkus.redis.client)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson3.module.kotlin)

    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    // ADR-0120: Temporal-backed payment orchestration. SDK and test environment versions
    // come from the shared catalog; worker enablement remains controlled by service config.
    // Shared TemporalConfig + TemporalClientProducer (ADR-0209 D1, #2572).
    implementation(project(":openbank-libs-temporal"))
    implementation(libs.temporal.sdk)
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-market"))
    implementation(project(":openbank-libs-iso20022"))
    implementation(project(":openbank-libs-runtime"))

    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation(libs.mockk)
    testImplementation(libs.wiremock.standalone)
    // Consumer-driven contract tests (ADR-0063 P1 ledger, P2 fx + balance cover).
    testImplementation(libs.pact.consumer)
    // Restored Pact consumers use the external Jackson 2 API.
    testImplementation(libs.jackson2.module.kotlin)
    // Provider verification (ADR-0063 P2 Batch A): account-service calls POST /api/v1/transactions.
    testImplementation(libs.pact.provider)
    // CI infra sweep (#578): isolated PostgreSQL + Redpanda (Kafka) per test JVM.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.redpanda)
    // Assertion-backed trace contracts: the integration test owns the exporter and emits
    // a machine-readable marker only after its span/attribute assertions pass.
    testImplementation(project(":openbank-libs-testing"))
    // ADR-0120 Phase 1: in-memory Temporal test environment for the payment workflow tests.
    testImplementation("org.awaitility:awaitility") // Quarkus BOM; bounded real-server routing assertions.
    testImplementation(libs.temporal.testing)
    testImplementation(libs.grpc.inprocess)
}

kover {
    reports {
        filters {
            excludes {
                annotatedBy("jakarta.ws.rs.Path")
                annotatedBy("io.quarkus.runtime.annotations.RegisterForReflection")
                // StartupEvent observer (ADR-0120 P1): can't be unit-tested without @QuarkusTest;
                // only exercised when the Temporal flag is enabled.
                classes("com.openbank.transaction.application.workflow.PaymentWorkerRegistrar")
            }
        }
        verify {
            rule {
                bound {
                    minValue = 85
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: write generated consumer contracts to pacts/ and forward broker config for provider
// verification (ADR-0063 P1/P2). pactbroker.* props are injected by CI with -D.
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

tasks.withType<Test> {
    // The forked test JVM, not the Gradle daemon (issue #5043). `org.gradle.jvmargs=-Xmx3g` in
    // gradle.properties and `GRADLE_OPTS` in `_service-ci.yml` both size the DAEMON; a Test task
    // forks its own JVM and takes Gradle's default heap unless told otherwise, so this module ran
    // the fleet's heaviest IT suite on that default while nine siblings (account, balance,
    // delegation, fx, ledger, lending, notification, sepa-payment, product-catalog) set a value.
    //
    // Measured 2026-09-12 on #5043's branch, which adds one profiled @QuarkusTest to this module:
    //   default heap -> `OutOfMemoryError: Java heap space`, task FAILED after 232 tests
    //   2g           -> 256 tests, 0 failures
    // `main` itself fits in the default, which is why nothing has flagged this: the module sits on
    // the edge, and the next IT is what goes over it. An exhausted fork does not fail as an OOM at
    // the assertion — on CI the same branch failed with all four of that IT's tests timing out at a
    // uniform ~30s `SocketTimeoutException`, i.e. a starved fork looks like the SUBJECT hanging.
    maxHeapSize = "2g"

    // Fail fast, not fail wide (issue #5940). This module boots a real Kafka producer against a
    // Redpanda Testcontainer, and Quarkus tears that container down whenever the set of
    // @QuarkusTestResource classes changes between test classes. A producer left over from the
    // previous boot then retries against a dead port. On job 96416555756 that left the job with no
    // output but reconnect attempts from 12:09:46Z until it was cancelled at the 45-minute fleet
    // job timeout at 12:43:38Z, and `build/test-results/` was never written — so the job burned a
    // full runner slot and produced no JUnit XML to diagnose from.
    //
    // The Kafka client bounds in src/test/resources/application.properties are the direct fix. This
    // is the backstop for anything else in this module that can stall past a test boundary: JUnit
    // kills the test at 8 minutes and the module goes RED with a named test, instead of sitting on
    // a runner until the fleet job timeout takes the whole matrix down with it. Same guard and same
    // value as openbank-swift-service, added there for the same failure shape (#2320 item 3).
    systemProperty("junit.jupiter.execution.timeout.default", "8m")

    // The JUnit timeout above only fires while a test is RUNNING, and the #5940 hang was not that:
    // the last test activity was at 12:09:46Z and the job was cancelled at 12:43:38Z, with seven
    // `Terminate orphan process: pid (java)` at teardown. A Kafka producer's network thread is
    // non-daemon and keeps reconnecting for as long as the producer object is open, so a leaked
    // Quarkus application from a previous boot can hold its JVM alive after every test has
    // finished — a state no per-test timeout can observe.
    //
    // Gradle's task timeout does cover it: it bounds the whole task, forked JVM included. At 25
    // minutes the module fails with a named task, 20 minutes inside the 45-minute fleet job
    // timeout, which is what lets the `build/test-results/**/*.xml` upload actually run. In the
    // #5940 job it did not: `No files were found with the provided path:
    // openbank-transaction-service/build/test-results/`. A cancelled job produces no report at
    // all, so the cost is not just the runner slot — it is that nothing survives to diagnose from.
    timeout.set(Duration.ofMinutes(25))
}

// Mutation testing on the money-path domain (ADR-0063 / ADR-0030 D3; fleet rollout #1266). Weekly +
// manual via pitest.yml, advisory — never a per-PR gate. info.solidsoft.pitest 1.19.0 supports Gradle 9.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.transaction.domain.*")
    targetTests = setOf("com.openbank.transaction.domain.*", "com.openbank.transaction.application.usecase.*")
    // Advisory for now (ADR-0063): the pitest.yml job reports the score and warns below 70%; the
    // Gradle task itself must not fail the run, so the threshold is 0. Raise to block later.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.transaction.domain.*Kt")
}

// Isolated old SDK runtime demonstrates the compatibility boundary, not SDK rollback safety.
val temporalLegacyRuntime by configurations.creating {
    isCanBeConsumed = false
    val original = configurations.testRuntimeClasspath.get()
    extendsFrom(original)
    attributes {
        original.attributes.keySet().forEach { key ->
            @Suppress("UNCHECKED_CAST")
            val typed = key as Attribute<Any>
            attribute(typed, requireNotNull(original.attributes.getAttribute(typed)))
        }
    }
    resolutionStrategy.eachDependency {
        if (requested.group == "io.temporal") useVersion("1.25.1")
    }
}

val temporalLegacyReplay by tasks.registering(Test::class) {
    description = "Verify original history replay and explicit rejection of modern SDK flags on SDK 1.25.1"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().output + sourceSets.main.get().output + temporalLegacyRuntime
    filter { includeTestsMatching("*PaymentWorkflowReplayTest") }
    systemProperty("openbank.payment.replay.expected-sdk", "1.25.1")
    shouldRunAfter(tasks.test)
}

val retainedWorkerManifestTest by tasks.registering(Exec::class) {
    description = "Validate retained worker selectors, image immutability and isolation"
    group = "verification"
    workingDir(projectDir)
    commandLine("python3", "-m", "unittest", "discover", "-s", "deploy", "-p", "test_*.py")
}

tasks.check { dependsOn(temporalLegacyReplay, retainedWorkerManifestTest) }

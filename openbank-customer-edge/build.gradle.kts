// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
}

// Consumer contracts share this test helper without compiling the full test suite.
kotlin.sourceSets.named("consumerPactTest") {
    kotlin.include("com/openbank/customeredge/infrastructure/rest/InMemoryPaymentSessionBackend.kt")
}

// Multiple Quarkus profiles retain application/Kafka state during the suite. The full
// suite exhausted Gradle's default test heap after adding the isolated overload profile.
// Keep the measured increase local to this service's test JVMs.
tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
}

dependencies {
    implementation("io.quarkus:quarkus-load-shedding")
    // OpenTelemetry instrumentation: customer-edge shipped the Quarkus Redis/Kafka/REST client
    // libs with no tracer, so the service emitted zero spans — every trace-evidence cell in the
    // test-intelligence matrix read as a gap. This wires the OTLP exporter like the rest of the
    // fleet (same fix as finrep-service).
    implementation(libs.quarkus.opentelemetry)
    testImplementation("io.quarkus:quarkus-junit-component")
    // Micrometer + Prometheus registry: customer-edge had no MeterRegistry, so it
    // exposed no /q/metrics surface and the openbank-services PodMonitor scraped a
    // 404 -> TargetDown. Adding this wires /q/metrics on the management port like
    // the rest of the fleet (ADR-0077 / ADR-0079).
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    // Redis: pending-onboarding store for four-eyes auto-resume (ADR-0072), keyed by caseId;
    // also backs the WebAuthn RP challenge/credential store (ADR-0066 F2) on the same instance.
    implementation(libs.quarkus.redis.client)
    // WebAuthn RP verification (ADR-0066 F2 native passkey) — registration/authentication
    // ceremony crypto (attestation + assertion). Pinned old on purpose; see libs.versions.toml.
    implementation(libs.webauthn4j.core)
    // ADR-0192 screen feedback: screenshots go to object storage via the shared ObjectStorePort
    // (ADR-0161). openbank-libs-runtime compiles S3ObjectStore against the AWS SDK as compileOnly,
    // so a service selecting openbank.objectstore.backend=s3 must bring the SDK itself — and the
    // port's suspend API needs coroutines on the runtime classpath (the edge is otherwise
    // coroutine-free; it is used from a @Blocking worker thread via runBlocking).
    implementation(libs.aws.sdk.s3)
    implementation(libs.kotlinx.coroutines.core)

    implementation(project(":openbank-libs"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.mockk)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.redpanda)
    // Provider-side Pact verification (ADR-0063, issue #2322): replays copilot's
    // CustomerEdgeContractConsumerTest against a real booted instance.
    testImplementation(libs.pact.provider)
    // Consumer-side Pact (ADR-0063, issue #2990): customer-edge is a CONSUMER of account-service's
    // delegated-payment authorization decision — the call that decides whether a delegate may
    // debit a shared account. Nothing else can catch a wrong path or parameter name there: the
    // edge's UpstreamClient is a plain HTTP client with no generated stub, so a unit test proves
    // only that the edge agrees with itself (#2269). Replayed by
    // account-service's AccountPactFolderProviderVerificationTest on every PR.
    testImplementation(libs.pact.consumer)
    // ADR-0006: the AsyncAPI message schemas are validated against what each publisher really
    // serialises (EdgeAsyncApiPublisherSchemaTest). Same validator/version the fleet already pins.
    testImplementation("com.networknt:json-schema-validator:1.5.9") {
        exclude(group = "com.fasterxml.jackson.dataformat", module = "jackson-dataformat-yaml")
    }
    // Synthesizes the customer JWT (party_id claim) @TestSecurity alone cannot set for a
    // quarkus-oidc-backed resource server — same mechanism openbank-mcp-service already uses.
    testImplementation(libs.quarkus.test.security.oidc)
    // CustomerEdgeMissingParamStatusIT (#3624): the missing-parameter defect lives in JAX-RS
    // parameter injection, so it is only observable over real HTTP — a unit test calling the
    // handler supplies the very argument the framework does not.
}

// This Docker-backed Redis test passes by itself, but its fixed 5s command timeout has repeatedly
// expired at the end of the full Quarkus-heavy suite in CI. Keep the cross-replica proof in the
// build, but run it in a fresh test JVM after `test` has released its Kafka/Redis containers and
// Vert.x threads. Kover still instruments this Test task and the check lifecycle still requires it.
tasks.named<Test>("test") {
    // CustomerDisputeViewTest reads the contract dispute-service publishes; without this a change to
    // that file alone would leave the test up to date.
    inputs.file(rootProject.file("openbank-dispute-service/src/main/resources/openapi.yaml"))
        .withPropertyName("disputeServiceOpenApi")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    exclude("**/PaymentSessionStoreCrossReplicaTest.class")
    // The suite boots many distinct @QuarkusTest applications in one JVM; at the default heap the
    // executor died with OutOfMemoryError once DelegatedAccountsListIT added one more boot.
    maxHeapSize = "2g"
    // EdgeAsyncApiPublisherSchemaTest reads this contract by relative path. Without declaring it, a PR that
    // edits only the YAML could get :test FROM-CACHE and pass without validating the new schema.
    inputs.file(rootProject.file("openbank-contracts/openbank-customer-edge/asyncapi.yaml"))
        .withPropertyName("customerEdgeAsyncApi")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

val paymentSessionStoreCrossReplicaTest = tasks.register<Test>("paymentSessionStoreCrossReplicaTest") {
    description = "Verify nearby-pay sessions are shared across Redis-backed customer-edge replicas"
    group = "verification"
    dependsOn(tasks.named("testClasses"))
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter.includeTestsMatching("com.openbank.customeredge.infrastructure.rest.PaymentSessionStoreCrossReplicaTest")
    shouldRunAfter(tasks.named("test"))
}

tasks.named("check") {
    dependsOn(paymentSessionStoreCrossReplicaTest)
}

// Pact: read consumer pacts from the shared pacts/ dir at the repo root (git-pact, ADR-0063).
// NOTE: must be set on the test JVM fork, not the Gradle daemon (System.setProperty would not propagate).
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

// Coverage floor (ADR-0020, ratchet-only — sweep #466: this module previously had NO
// koverVerify gate at all). Floor = measured LINE coverage at introduction minus ~5 pt
// headroom; raise-only from here. Same excludes rationale as ledger/billing: thin REST
// adapters are covered by API ITs, reflection DTOs are data holders.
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
                    minValue = 37 // measured 41.8% (223/534) at introduction
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

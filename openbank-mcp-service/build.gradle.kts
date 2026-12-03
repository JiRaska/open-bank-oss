// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

plugins {
    id("openbank.quarkus-service")
}

dependencies {
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.scheduler)
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.opentelemetry)
    implementation(libs.quarkus.config.yaml)
    // M2M client-credentials token attached to the downstream account/balance/transaction/consent
    // RestClient calls (ADR-0195 step 2) — same pattern as openbank-agent-service's ServiceClients.
    implementation(libs.quarkus.oidc.client.reactive.filter)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    // ADR-0224 D2: the agent-session store — this service's first persistence (governance.yaml's
    // ownsNoDatabase note anticipated exactly this step). The reactive pg client is what creates
    // the pool hibernate-reactive boots from — jdbc.postgresql alone is only the Flyway/driver leg.
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.kotlinx.coroutines.core)
    // ADR-0383 P4 (#16590): the customer channel's shared DPoP replay store and D5.3 budgets, so
    // replicas share one replay window. The fleet's existing Valkey client (customer-edge, vop, ...).
    implementation(libs.quarkus.redis.client)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    // Apache-2.0 shared libs — copyleft may consume permissive (ADR-0136). The shared ADR-0034 PDP
    // (PolicyDecisionPoint / OpaSidecarPolicyDecisionPoint) lives here.
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    // #13169: the account-service operations and DTOs are generated from its openapi.yaml (ADR-0319).
    implementation(project(":openbank-client-account"))
    testImplementation(project(":openbank-libs-testing"))
    // Stubs the generated account-service client (#13169): it returns raw JAX-RS Responses.
    testImplementation(libs.mockk)
    // Test-only (ADR-0384 D1): McpMetricsAdapterTest scrapes a real PrometheusMeterRegistry, because
    // only Prometheus refuses a second tag-key set under one meter name — a SimpleMeterRegistry
    // accepts it, so it cannot prove the agent placeholders are needed. Same artifact, version and
    // CVE rationale as openbank-campaign-service's copy (1.17.0, GHSA-g3pr-3p32-fp23).
    testImplementation("io.micrometer:micrometer-registry-prometheus:1.17.0")
    // Consumer-driven contract tests (ADR-0063, issue #2255 dimension C3). mcp's read ports became
    // real HTTP clients in #2262 and are not wired as the default yet — pinning the routes now is
    // what keeps the ADR-0195 cutover from shipping a call to a path that does not exist (#2269).
    testImplementation(libs.pact.consumer)
    // @TestSecurity + @OidcSecurity(claims=...) — simulates a validated agent OAuth token
    // (sub, consent_id) for McpAuditEventIT (ADR-0195 step 4), no real IdP round-trip.
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    // Session-store integration tests against a real Postgres (ADR-0224 D2).
    testImplementation(libs.testcontainers.postgresql)
}

// The fuzz layer (#16617) deliberately sends 1 MiB and 11 MiB bodies; the harness, RestAssured and
// the response capture each hold a copy, which does not fit the default 512 MiB worker heap.
tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
}

// The customer-channel shared-store boot gate (#16590) is proved on the built fast-jar in
// LaunchMode.NORMAL, so it needs quarkusBuild and runs in its own task, not in `test`.
tasks.named<Test>("test") {
    exclude("**/CustomerChannelBootGuardIT.class")
    // Every @QuarkusTest profile here boots its own app plus its own Postgres/Kafka dev services
    // (~25 boots), and Gradle runs the classes serially in ONE JVM, so the hosted 4-vCPU runner
    // spends ~8 min in `test` where a workstation spends ~4. Two forks halve the serial boot
    // chain without touching a single test: every Quarkus port is ephemeral (the convention
    // plugin sets quarkus.http.test-port=0 etc.) and each fork owns its containers, so the forks
    // cannot collide. Kept at 2, not the CPU count, because each fork also runs a database and a broker.
    maxParallelForks = 2
}

val customerBootGuardIT = tasks.register<Test>("customerBootGuardIT") {
    description = "Verify the customer channel refuses to boot without a configured shared Valkey store"
    group = "verification"
    dependsOn(tasks.named("testClasses"), tasks.named("quarkusBuild"))
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter.includeTestsMatching("*CustomerChannelBootGuardIT")
    systemProperty(
        "openbank.test.mcp.runner",
        layout.buildDirectory.file("quarkus-app/quarkus-run.jar").get().asFile.absolutePath,
    )
}

tasks.named("check") { dependsOn(customerBootGuardIT) }

kover {
    reports {
        verify {
            rule {
                bound {
                    // Ratchet floor (ADR-0020). Raise-only. 55 at introduction; the audit-event
                    // tests (#2207) took the measured value to 82.1% LINE, so the floor moves to 75
                    // (~7pt headroom) rather than leaving a 27pt gap the ratchet cannot see through.
                    minValue = 75
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: write the generated consumer contracts into the repo-root pacts/ dir (git-pact, ADR-0063),
// where the providers replay them. The consumer tests rewrite the files on every run and the result
// is committed; pact-drift-check.yml fails the build if a committed pact and a fresh regeneration
// diverge. NOTE: must be set on the test JVM fork, not the Gradle daemon (System.setProperty would
// not propagate). The pactbroker.* keys are forwarded so CI's publish step behaves as elsewhere.
// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

// Package ownership inputs exactly as declared by each service, alongside canonical labels.
tasks.named<Copy>("processResources") {
    from(rootProject.file(".")) {
        include("openbank-*/governance.yaml")
        into("business-domains")
    }
    from(rootProject.file("openbank-libs/governance/domain-taxonomy.json")) {
        into("business-domains")
        rename { "taxonomy.json" }
    }
}

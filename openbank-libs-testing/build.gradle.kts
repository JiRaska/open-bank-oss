// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import com.openbank.buildlogic.BomAlignmentExtension

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kover)
    id("openbank.static-analysis")
    id("openbank.quarkus-bom-alignment")
    // Same gap as openbank-simulation (see the pins file's own comment): force() is
    // project-local, so a project(...) consumer's force never reaches this module's OWN
    // standalone resolution. This module isn't a Quarkus service (no openbank.quarkus-service
    // to carry the pins transitively) and pulls testcontainers -> docker-java directly, which
    // resolves its own old netty-handler:4.1.133.Final/etc — invisible to every consuming
    // service (their own force always wins in their own resolution) but still submitted to
    // GitHub's dependency graph as this module's standalone testRuntimeClasspath, keeping
    // Dependabot alerts open fleet-wide. (#1728 already fixed this same gap narrowly for
    // postgresql alone; this closes it for every other pin in the shared file at once.)
    id("openbank.dependency-vulnerability-pins")
    `java-library`
    `maven-publish`
}

group = "com.openbank"
version = "0.1.0-SNAPSHOT"

repositories {
    maven("https://maven-central.storage-download.googleapis.com/maven2/")
    mavenCentral()
}

dependencies {
    api(libs.kotlin.stdlib)
    api(libs.kotlin.reflect)

    // Test-framework surface the conformance kits expose in their public abstract classes —
    // `api` so a consuming service's testImplementation(project(":openbank-libs-testing"))
    // pulls these transitively without redeclaring them.
    api(platform(libs.junit.bom))
    api(libs.junit.jupiter)
    api(libs.assertj)

    // Trace-contract kit exposes SpanData/SpanExporter in its public test API. Keep the
    // SDK version aligned with the fleet's Quarkus OpenTelemetry line rather than making
    // every consumer reinvent an in-memory exporter and ad-hoc span assertions.
    api("io.opentelemetry:opentelemetry-sdk:1.62.0")

    // AuditEventTime parses a producer's real outbox payload with the same Jackson the audit
    // consumer uses. jsr310 (not bare databind) because it carries jackson-databind/core
    // transitively at the catalog's pinned `jackson` version, and this module has no Quarkus BOM
    // to align them — the same reason the direct pins further down are spelled out.
    api(libs.jackson.datatype.jsr310)

    // JAX-RS + CDI security annotation types the authz conformance kit reflects over
    // (jakarta.ws.rs.GET/POST/.../jakarta.annotation.security.PermitAll/RolesAllowed).
    // No Quarkus BOM here (this module isn't a Quarkus service), so pinned directly —
    // same coordinates openbank-libs-runtime already uses for the identical types.
    api("jakarta.ws.rs:jakarta.ws.rs-api:3.1.0")
    api("jakarta.annotation:jakarta.annotation-api:3.0.0")

    // Money test-data builders + outbox dispatch conformance kit (issue #467) — Money/
    // CurrencyCode/OutboxMessage/OutboxEntry/OutboxKafkaHeaders are all genuinely shared
    // domain types (openbank-libs-domain), unlike JournalEntry/JournalLine which live
    // per-service.
    api(project(":openbank-libs-domain"))
    // ADR-0352: the golden-scenario runner evaluates product IR with the production arithmetic
    // (FinanceProductArithmetic) so a scenario proves the same code path a consumer runs.
    api(project(":openbank-libs-finance"))
    // Same version pin as openbank-ledger-service/openbank-balance-service's own property
    // suites and openbank-libs-domain's MoneyPropertyTest — kept a direct GAV like theirs.
    api("io.kotest:kotest-property:5.9.1")
    // OpenApiWireValidator (#13210): `implementation`, NOT `api` — the validator and YAML parser are
    // not part of this module's public API, so they reach no consumer's compile classpath. Same
    // validator and yaml exclusion as libs-domain; snakeyaml-engine 2.7 is the pinned parser.
    implementation("com.networknt:json-schema-validator:1.5.9") {
        exclude(group = "com.fasterxml.jackson.dataformat", module = "jackson-dataformat-yaml")
    }
    implementation("org.snakeyaml:snakeyaml-engine:2.7")
    // quarkus-vertx: VertxContextSupport (reactive Panache needs a Vert.x duplicated context).
    // quarkus-messaging-kafka: OutgoingKafkaRecordMetadata (kafka-api), for reading the produced
    // record's key/headers back out of the in-memory connector's sink.
    // This plain JVM library reads Quarkus versions from the shared platform catalog.
    api("io.quarkus:quarkus-vertx:${libs.versions.quarkus.asProvider().get()}")
    api("io.quarkus:quarkus-messaging-kafka:${libs.versions.quarkus.asProvider().get()}")
    // Bridges a Kotlin suspend block into the Uni VertxContextSupport.subscribeAndAwait expects
    // (io.smallrye.mutiny.coroutines.uni), matching LedgerOutboxDispatchIT's own pattern.
    api("io.smallrye.reactive:mutiny-kotlin:3.3.0")
    // Same version-pin situation as quarkus-vertx/quarkus-messaging-kafka above — this catalog
    // alias also has no version.ref (every other consumer relies on the Quarkus BOM).
    api("io.smallrye.reactive:smallrye-reactive-messaging-in-memory:4.37.0")

    // Testcontainers resource kit — QuarkusTestResourceLifecycleManager (from quarkus-junit5,
    // which transitively brings quarkus-test-common) + the container types the canonical
    // Postgres*TestResource classes provision. No Quarkus BOM here either; a consuming
    // service's own enforcedPlatform(libs.quarkus.bom) aligns final resolved versions.
    // Read the version from the catalog even without a service's enforced platform.
    // quarkus-test-common (not the heavier quarkus-junit5) — just enough for
    // QuarkusTestResourceLifecycleManager / ResourceArg, without quarkus-junit5's full
    // RestAssured + JUnit5-extension transitive graph, which pulled in an older docker-java
    // that shadowed this module's own constraint below.
    api("io.quarkus:quarkus-test-common:${libs.versions.quarkus.asProvider().get()}")
    api(libs.testcontainers)
    api(libs.testcontainers.postgresql)
    api(libs.testcontainers.redpanda)

    // testcontainers 1.x transitively pulled docker-java-*:3.4.0, whose default API-version
    // negotiation is rejected by newer Docker daemons requiring a minimum API >= 1.40
    // ("client version 1.32 is too old") — the exact failure this constraint fixes, confirmed
    // by diffing resolved versions against a real Quarkus service (BOM-aligned to 3.7.1, works
    // fine) vs this module unconstrained (3.4.0, fails). Every BOM-aligned consumer never hits
    // this because enforcedPlatform(libs.quarkus.bom) already pins 3.7.1; this module has no
    // BOM, so pin explicitly instead.
    constraints {
        // The Quarkus BOM here covers compilation and tests, leaving runtimeClasspath unaligned.
        runtimeOnly("org.eclipse.parsson:parsson:${libs.versions.parsson.get()}")
        api("com.github.docker-java:docker-java-api:3.7.1")
        api("com.github.docker-java:docker-java-transport:3.7.1")
        api("com.github.docker-java:docker-java-transport-zerodep:3.7.1")
    }

    // Real JDBC round-trip in the kit's own self-test (PostgresTestResourcesTest) — not
    // pulled transitively by testcontainers-postgresql, which only drives the container.
    // Declared version matches the same patched line openbank.dependency-vulnerability-pins
    // forces fleet-wide (issue #461, now applied to this module too — see the plugins block
    // above) purely for readability; force() would win over any version requested here anyway.
    testImplementation("org.postgresql:postgresql:42.7.13")

    // Listener-auth parity kit (#12511): QuarkusTestProfile and the SmallRye YAML source that reads
    // the service's own %prod keys. compileOnly — every consuming service already carries
    // quarkus-junit5 and quarkus-config-yaml under its Quarkus BOM, which picks the runtime version.
    // The BOM is applied to these two configurations only, so they resolve the versions the
    // services do (and that verification-metadata already pins) without imposing it on `api`.
    compileOnly(enforcedPlatform(libs.quarkus.bom))
    compileOnly(libs.quarkus.junit5)
    // SecurityIdentity for ApprovalEndpointConformance; services supply it at test runtime.
    compileOnly("io.quarkus.security:quarkus-security")
    compileOnly("io.smallrye.config:smallrye-config-source-yaml")
    // @Produces / @Singleton on TraceContractRecorder; every consuming service has the CDI API.
    compileOnly("io.quarkus:quarkus-arc")
    // M2mOidcClientIdentityWiringConformance reflects over the rest-client annotations a consuming
    // service already carries (quarkus-rest-client-oidc-filter, quarkus-rest-client) and parses its
    // application.yaml with the snakeyaml the YAML config source brings.
    compileOnly(libs.quarkus.oidc.client.reactive.filter)
    compileOnly(libs.quarkus.rest.client.reactive)
    testImplementation(enforcedPlatform(libs.quarkus.bom))
    testImplementation("io.smallrye.config:smallrye-config-source-yaml")
    testImplementation(libs.quarkus.junit5)
    testImplementation("io.quarkus:quarkus-arc")
    testImplementation(libs.quarkus.oidc.client.reactive.filter)
    testImplementation(libs.quarkus.rest.client.reactive)

    testImplementation(libs.mockk)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

configure<BomAlignmentExtension> {
    exceptions.put(
        "com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.23.1",
        "fleet Jackson line from the version catalog, newer than the BOM",
    )
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    // Track the public JVM surface; check/build reject unreviewed ABI drift.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
    jvmToolchain(25)
    compilerOptions { freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property") }
}

// Measured 2026-09-26 over two independent `koverXmlReport` runs (both 51.57% LINE, no
// variance observed): floor set to floor(min(run1, run2)) - 2 per the fleet's flaky-koverVerify
// ratchet convention (koverVerify has been observed to vary run-to-run on other modules, e.g.
// consent-service ~10% of runs). Ratchet-only: never lower this.
kover {
    reports {
        // OutboxRepositoryV2ConformanceIT (ADR-0327 D9) is an abstract @Test harness that only
        // executes inside a booted adopter service (reactive Panache needs a Vert.x context and a
        // real outbox table); nothing in this module can run it, so counting it would lower the
        // measured ratio without saying anything about coverage. Excluded, not the floor lowered.
        filters {
            excludes {
                classes("com.openbank.libs.testing.outbox.OutboxRepositoryV2ConformanceIT*")
                // Same reason (#12511): the listener-auth parity kit boots a service with its own
                // %prod listener shape over real TLS; only an adopter's @QuarkusTest can run it.
                // ProductionListenerKeys, the part that runs without Quarkus, stays measured.
                classes(
                    "com.openbank.libs.testing.mtls.ListenerAuthParityConformance*",
                    "com.openbank.libs.testing.mtls.ListenerMaterial*",
                    "com.openbank.libs.testing.mtls.ProductionListenerProfile*",
                    // Same reason: an abstract @Test harness (one case per approval-endpoint
                    // invariant) that only runs inside an adopter service's own test source set,
                    // where the SecurityIdentity and the endpoint class exist.
                    "com.openbank.libs.testing.approval.ApprovalEndpointConformance*",
                )
            }
        }
        verify {
            rule {
                bound {
                    minValue = 49
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

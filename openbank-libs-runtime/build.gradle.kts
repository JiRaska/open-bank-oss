// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

import com.openbank.buildlogic.BomAlignmentExtension

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.jandex)
    alias(libs.plugins.kover)
    id("openbank.static-analysis")
    id("openbank.quarkus-bom-alignment")
    // Fleet-wide Netty/Jackson/etc. patch-version floors (issue #461).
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
    // Domain module — pure Kotlin/JVM; re-exported as api() so dependents on runtime
    // also see domain types without an explicit dependency.
    api(project(":openbank-libs-domain"))
    // Serialization belongs at the runtime boundary. Preserve the existing
    // runtime/umbrella consumer classpath after narrowing the domain dependency API.
    api(libs.kotlin.reflect)
    api(libs.jackson.module.kotlin)
    api(libs.jackson.datatype.jsr310)

    // EXCEPTION: BearerTokenClientHeadersFactory implements microprofile-rest-client's
    // ClientHeadersFactory. Shipped transitively as api() — see openbank-libs build.gradle.kts
    // for the full rationale (NoClassDefFoundError on services without rest-client extension).
    api("org.eclipse.microprofile.rest.client:microprofile-rest-client-api:4.0")

    // Framework APIs — compileOnly (services provide impls via Quarkus platform BOM).
    // Versions MUST equal what the CURRENT quarkus-bom (libs.versions.toml: quarkus) ships —
    // these literals do not float with a platform bump, so they rot silently (verifyBomAlignment,
    // part of `check`, compares them). Caught live
    // 2026-08: this block's io.micrometer:micrometer-core stayed pinned to 1.14.5 across the
    // Quarkus 3.33.2->3.38.0 bump (#2700), long after quarkus-bom:3.38.0 started managing
    // 1.17.0 for every service. Nothing here failed to compile — compileOnly/testImplementation
    // don't reach a consuming service's runtime classpath — but this module's OWN dependency
    // graph submission still reported the stale 1.14.5, and a later-disclosed GHSA against
    // the 1.14.x line (CVE-2026-40984, no patched release on that line at all) turned six
    // months of unnoticed drift into a fleet-wide dependency-review failure on every PR
    // (issue #5482). Re-check this whole block against the BOM's actual managed versions on
    // every Quarkus platform bump, not just the ones a compile error would catch.
    compileOnly("jakarta.ws.rs:jakarta.ws.rs-api:3.1.0")
    // RateLimitFilter registers a completion callback on the server request context. Every
    // consuming service already ships this through quarkus-rest.
    compileOnly("io.quarkus.resteasy.reactive:resteasy-reactive:${libs.versions.quarkus.asProvider().get()}")
    compileOnly("jakarta.annotation:jakarta.annotation-api:3.0.0")
    compileOnly("jakarta.enterprise:jakarta.enterprise.cdi-api:4.1.0")
    // @InterceptorBinding / @Nonbinding for the Authorize and FeatureFlag annotations, which
    // moved here from libs-domain in #3670 (CDI is framework — ADR-0122's runtime side).
    // Declared explicitly rather than leaned on transitively via cdi-api.
    compileOnly("jakarta.interceptor:jakarta.interceptor-api:2.2.0")
    compileOnly("jakarta.inject:jakarta.inject-api:2.0.1")
    compileOnly("org.eclipse.microprofile.config:microprofile-config-api:3.1.1")
    // OidcClientRefreshMarginCustomizer (#20421) implements a SmallRye Config interface. quarkus-core
    // brings the SmallRye Config version services run on, so there is no second version to keep in step.
    compileOnly("io.quarkus:quarkus-core:${libs.versions.quarkus.asProvider().get()}")
    compileOnly("org.jboss.logging:jboss-logging:3.6.3.Final")
    compileOnly("io.quarkus:quarkus-redis-client:${libs.versions.quarkus.asProvider().get()}")
    compileOnly("io.smallrye.reactive:mutiny-kotlin:3.3.0")
    compileOnly("jakarta.persistence:jakarta.persistence-api:3.2.0")
    compileOnly("org.eclipse.microprofile.rest.client:microprofile-rest-client-api:4.0")
    compileOnly("io.quarkus:quarkus-hibernate-reactive-panache-kotlin:${libs.versions.quarkus.asProvider().get()}")
    // Test-only, and deliberately not `implementation`: the persistence exception mappers reference
    // Hibernate types, but a service without an ORM must not inherit one from libs-runtime just to
    // get the shared error handling. compileOnly keeps it off every consumer's runtime classpath;
    // this line only lets libs-runtime's OWN tests construct a DataException to assert against.
    testImplementation(
        "io.quarkus:quarkus-hibernate-reactive-panache-kotlin:${libs.versions.quarkus.asProvider().get()}",
    )
    compileOnly("io.quarkus:quarkus-scheduler:${libs.versions.quarkus.asProvider().get()}")
    compileOnly("org.eclipse.microprofile.fault-tolerance:microprofile-fault-tolerance-api:4.1.2")
    // 1.14.5 -> 1.17.0: GHSA-g3pr-3p32-fp23 / CVE-2026-40984 (HIGH, DoS in Micrometer's HTTP
    // server instrumentations). The 1.14.x line has NO fix (advisory's first_patched_version
    // is null for 1.14.0-1.14.14); the fix landed in 1.15.12+/1.16.6+. This module doesn't apply
    // the Quarkus platform BOM (it's a plain kotlin-jvm library, not a Quarkus service), so this
    // literal is what actually reaches the dependency graph dependency-review scans — NOT the
    // quarkus-bom:3.38.0 constraint every real service resolves through
    // (`./gradlew :openbank-account-service:dependencyInsight --dependency io.micrometer:micrometer-core`
    // confirms real services already land on 1.17.0). 1.17.0 matches that resolved version
    // exactly, consistent with this block's "MUST equal what quarkus-bom ships" convention.
    // Issue #5482.
    compileOnly("io.micrometer:micrometer-core:1.17.1")
    compileOnly("io.quarkus:quarkus-security:${libs.versions.quarkus.asProvider().get()}")
    compileOnly("org.eclipse.microprofile.jwt:microprofile-jwt-auth-api:2.1")
    compileOnly("io.quarkus:quarkus-arc:${libs.versions.quarkus.asProvider().get()}")
    // Startup warm-up (HibernateReactiveWarmup): VertxContextSupport supplies the Vert.x context
    // Hibernate Reactive needs off the event loop. Every service already ships quarkus-vertx.
    compileOnly("io.quarkus:quarkus-vertx:${libs.versions.quarkus.asProvider().get()}")
    // MalformedAcceptHeaderSanitizer (#17597) registers a Vert.x HTTP request filter via the
    // io.quarkus.vertx.http.runtime.filters.Filters API — before routing/auth/negotiation, so it
    // covers the error-response paths a JAX-RS @PreMatching filter cannot. quarkus-vertx-http is
    // the base HTTP layer every consuming service already ships (transitively via quarkus-rest).
    compileOnly("io.quarkus:quarkus-vertx-http:${libs.versions.quarkus.asProvider().get()}")
    // StartupWarmup (#11890): the readiness check implements MicroProfile Health, which every
    // consuming service already ships via quarkus-smallrye-health. (The reactive Pool ping is
    // reflective on purpose: the sql-client's transitive POMs are not in verification-metadata,
    // and four services carry no reactive datasource at all.)
    compileOnly("org.eclipse.microprofile.health:microprofile-health-api:4.0.1")
    // SyntheticTaintRequestFilter binds the trusted synthetic classification into OTel baggage
    // for the lifetime of an inbound request. Keep this compileOnly: Quarkus services already
    // supply the API at runtime, and libs-runtime must not bring an observability SDK with it.
    compileOnly("io.opentelemetry:opentelemetry-api:1.62.0")

    // NulByteGuards: the fleet-wide U+0000 rejection (#5913). jackson-databind supplies
    // StringDeserializer/SimpleModule; quarkus-jackson supplies ObjectMapperCustomizer, the
    // registration hook. Both compileOnly for the same reason as everything above — every real
    // service already brings them via quarkus-rest-jackson.
    //
    // Keep Quarkus API coordinates aligned with the service platform catalog.
    compileOnly("com.fasterxml.jackson.core:jackson-databind:2.22.3")
    // ADR-0320 P2 (#16590): Jose4jDpopProofParser compiles against jose4j, which services get
    // transitively from quarkus-oidc (67 of 68 modules). compileOnly, so libs-runtime ships no JOSE
    // runtime dependency; the parser is a plain class a service constructs only when it opts in.
    // Version = what the current Quarkus BOM resolves (already in verification-metadata.xml).
    compileOnly("org.bitbucket.b_c:jose4j:0.9.7")
    compileOnly("io.quarkus:quarkus-jackson:${libs.versions.quarkus.asProvider().get()}")

    // S3ObjectStore (ADR-0161 D2) compiles against the real AWS SDK v2 `s3` module
    // (S3Presigner ships in the same artifact — no separate presigner dependency).
    // compileOnly, matching the convention above: this is NOT part of the Quarkus
    // platform BOM, so bundling it as implementation()/api() here would put the whole
    // AWS SDK on every consuming service's runtime classpath whether or not that service
    // ever selects the s3 backend. A service that sets openbank.objectstore.backend=s3
    // must add libs.aws.sdk.s3 (or an equivalent) to its OWN build.gradle.kts.
    compileOnly(libs.aws.sdk.s3)
    // Synthetic response tests need SDK types, not a network transport or a consumer runtime dependency.
    testImplementation(libs.aws.sdk.s3) {
        exclude(group = "software.amazon.awssdk", module = "apache-client")
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
    }

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testImplementation(libs.mockk)
    testImplementation("jakarta.ws.rs:jakarta.ws.rs-api:3.1.0")
    testImplementation("jakarta.persistence:jakarta.persistence-api:3.2.0")
    testImplementation("io.quarkus:quarkus-security:${libs.versions.quarkus.asProvider().get()}")
    testImplementation("org.bitbucket.b_c:jose4j:0.9.7")
    testImplementation("org.eclipse.microprofile.jwt:microprofile-jwt-auth-api:2.1")
    // OpaPolicyDecisionPointProducerTest reads @IfBuildProperty reflectively; an annotation whose
    // class is absent at runtime is silently dropped, so the test needs arc itself.
    testImplementation("io.quarkus:quarkus-arc:${libs.versions.quarkus.asProvider().get()}")
    testImplementation("org.eclipse.microprofile.health:microprofile-health-api:4.0.1")
    testImplementation("org.eclipse.microprofile.config:microprofile-config-api:3.1.1")
    testImplementation("org.jboss.resteasy:resteasy-core:6.2.12.Final")
    // MultipartParser.MalformedMessageException lives in the reactive-server artifact; the
    // classification test instantiates the real class so the by-name map key can never drift
    // from the class it names. Already in gradle/verification-metadata.xml (services resolve it).
    testImplementation("io.quarkus.resteasy.reactive:resteasy-reactive:${libs.versions.quarkus.asProvider().get()}")
    testImplementation("org.jboss.logging:jboss-logging:3.6.3.Final")
    testImplementation("jakarta.enterprise:jakarta.enterprise.cdi-api:4.1.0")
    // Kept in sync with the compileOnly pin above — CVE-2026-40984, issue #5482.
    testImplementation("io.micrometer:micrometer-core:1.17.1")
    // RedisApprovalStoreTest drives the REAL store — the four-eyes self-approval guard is the
    // single fleet-wide enforcement point for segregation of duties (#3349), and until that test
    // existed deleting it left every suite green. Both are compileOnly above, so the test source
    // set needs them explicitly; same pattern as quarkus-security and the FT API here.
    testImplementation("io.quarkus:quarkus-redis-client:${libs.versions.quarkus.asProvider().get()}")
    // NulByteGuardsTest drives the REAL ObjectMapper through the REAL customizer, so the module
    // registration and the deserializer are both exercised rather than asserted about.
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.22.3")
    testImplementation("io.quarkus:quarkus-jackson:${libs.versions.quarkus.asProvider().get()}")
    testImplementation("io.opentelemetry:opentelemetry-api:1.62.0")
    // ShutdownQuiescerTest constructs the real scheduler event types the observer matches by name.
    testImplementation("io.quarkus:quarkus-scheduler-api:${libs.versions.quarkus.asProvider().get()}")
    // ShutdownQuiescerTest exercises the public messaging API through the reflective boundary.
    // Test only: services without messaging must never inherit the optional framework.
    testImplementation("io.smallrye.reactive:smallrye-reactive-messaging-api:4.37.0")
    testImplementation("io.smallrye.reactive:mutiny-kotlin:3.3.0")
    // HashLinkedOutboxAuditEventPublisherTest asserts the @IfBuildProperty opt-in gate by reflection
    // (ADR-0323), so the annotation class must be on the test classpath; compileOnly above.
    testImplementation("io.quarkus:quarkus-arc:${libs.versions.quarkus.asProvider().get()}")
    testImplementation("org.eclipse.microprofile.config:microprofile-config-api:3.1.1")
    // ResilientCallMetrics classifies CircuitBreakerOpenException; the API is compileOnly above.
    testImplementation("org.eclipse.microprofile.fault-tolerance:microprofile-fault-tolerance-api:4.1.2")
    // Test-only: WorkflowLivenessMetricNamingTest checks the dotted meter name against Micrometer's
    // REAL PrometheusNamingConvention rather than trusting the hand-rolled dot -> underscore
    // rendering that the sentinel's PromQL depends on. The registry itself is never used at runtime
    // here — each service brings quarkus-micrometer-registry-prometheus itself.
    testImplementation("io.micrometer:micrometer-registry-prometheus:1.17.1")
    // OpenBaoTransitFieldProtectorIT drives a REAL openbao/openbao container (ADR-0320 P3 security
    // review): the stub-based AAD/rewrap tests cannot tell whether the stub matches the server.
    // 2.0.5 (the line the Quarkus BOM resolves for every service), not the catalog's 1.20.4: 1.20.x
    // negotiates Docker API 1.32, which Docker Engine 29 (min API 1.40) rejects, so the container
    // never starts and a local run can only SKIP. Measured 2026-09-27 on this module.
    // RedisIdempotencyStoreIT runs the store's three Lua scripts against a REAL Valkey: the unit
    // test only exercises a Kotlin twin of them, which cannot catch a Lua defect.
    // 2.0.5 is what the Quarkus BOM resolves for every service; the catalog's 1.20.4 bundles a
    // docker-java that current Docker Engines reject (API < 1.40), which would silently skip it.
    testImplementation("org.testcontainers:testcontainers:2.0.5")
    // OutboxClaimPlanIT (ADR-0327 D12) EXPLAINs the kernel's claim SQL over plain JDBC against a
    // Testcontainers Postgres — no Hibernate needed for a plan. Same driver line the fleet forces
    // (openbank.dependency-vulnerability-pins) and openbank-libs-testing already declares.
    testImplementation("org.postgresql:postgresql:42.7.13")
    // KeyedCallFilterClientTest drives the REAL Quarkus REST client engine (the JAX-RS client under
    // quarkus-rest-client) against a stub HTTP server, so the keyed-only retry classification of
    // ADR-0321 D2 is proven on actual 5xx / connect-refused / timeout failures rather than mocks.
    // Test-only; already in gradle/verification-metadata.xml because every service resolves it.
    testImplementation(
        "io.quarkus.resteasy.reactive:resteasy-reactive-client:${libs.versions.quarkus.asProvider().get()}",
    )
    // SafeVertxContextTest drives the REAL Vert.x context dispatch (runOnSafeVertxContext); compileOnly above.
    testImplementation("io.quarkus:quarkus-vertx:${libs.versions.quarkus.asProvider().get()}")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

configure<BomAlignmentExtension> {
    exceptions.put(
        "com.fasterxml.jackson.module:jackson-module-kotlin:2.23.1",
        "fleet Jackson line from the version catalog, newer than the BOM",
    )
    exceptions.put(
        "com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.23.1",
        "fleet Jackson line from the version catalog, newer than the BOM",
    )
    exceptions.put(
        "org.jboss.resteasy:resteasy-core:6.2.12.Final",
        "test only; the BOM's 6.2.19.Final has no gradle/verification-metadata.xml entry yet",
    )
}

tasks.test {
    useJUnitPlatform()
    val governanceRules = rootProject.file("openbank-libs/governance/rules.yaml")
    inputs.file(governanceRules)
        .withPropertyName("governanceRulesUnderTest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Test runs from projectDir; keep its input property independent of the checkout path.
    systemProperty("openbank.test.governance-rules", project.relativePath(governanceRules))
    // Ephemeral Quarkus test ports - see openbank.quarkus-service.gradle.kts, which this module
    // does not apply. Enforced by the `quarkus-test-ports-ephemeral` gate.
    systemProperty("quarkus.http.test-port", "0")
    systemProperty("quarkus.http.test-ssl-port", "0")
    systemProperty("quarkus.management.test-port", "0")
    jvmArgs("-Dnet.bytebuddy.experimental=true")

    // OutboxDeadLetterAlertNamingTest asserts that the committed PrometheusRule selector matches
    // what a real Micrometer registration exports — a producer/consumer seam whose two halves live
    // in different trees. Without declaring the rule file as an input, Gradle sees no reason to
    // re-run: editing the alert to `openbank_TOTALLY_WRONG` reports `test UP-TO-DATE` and BUILD
    // SUCCESSFUL, and only `--rerun-tasks` goes red. Combined with path-scoped CI — a gitops-only
    // PR never builds this module — the guard could not see the change it exists to catch.
    inputs.file(rootProject.file("openbank-infra/gitops/components/payments/prometheus-rules.yaml"))
        .withPropertyName("alertRulesUnderTest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("openbank-infra/gitops/components/billing/prometheus-rules-billing.yaml"))
        .withPropertyName("billingAlertRulesUnderTest")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("openbank-infra/gitops/components/referral/prometheus-rules-referral.yaml"))
        .withPropertyName("referralAlertRulesUnderTest")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // `every dead-letter gauge binding is covered here` derives its scope by walking the service
    // modules for `*OutboxDeadLetterGauge.kt`. Without these as declared inputs the task is
    // UP-TO-DATE when a NEW binding appears — measured: adding an uncovered gauge left the suite
    // green, so the scope guard was blind to the one event it exists to catch.
    inputs.files(
        rootProject.fileTree(rootProject.projectDir) {
            include("openbank-*/src/main/kotlin/**/*OutboxDeadLetterGauge.kt")
        },
    ).withPropertyName("deadLetterGaugeBindings")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

kover {
    reports {
        filters {
            excludes {
                classes("com.openbank.libs.web.ServiceInfoResource")
                classes("com.openbank.libs.persistence.outbox.PanacheOutboxEntity")
                classes("com.openbank.libs.persistence.outbox.PanacheOutboxEntityV2")
                // Reactive-Panache surface: only a booted service can execute it; its statement
                // TEXT is covered by OutboxSqlTest and its plan by OutboxClaimPlanIT (ADR-0327 D12).
                classes("com.openbank.libs.persistence.outbox.AbstractPanacheOutboxRepository")
                classes("com.openbank.libs.persistence.outbox.AbstractOutboxEntity")
            }
        }
        // Measured 2026-09-26 over two independent koverXmlReport runs (both 75.65% LINE, no
        // variance observed): floor = floor(min(run1, run2)) - 2, per the fleet's
        // flaky-koverVerify ratchet convention. Ratchet-only: never lower this.
        verify {
            rule {
                bound {
                    minValue = 73
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

kotlin {
    // Track the public JVM surface; check/build reject unreviewed ABI drift.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
    jvmToolchain(25)
    compilerOptions { freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property") }
}

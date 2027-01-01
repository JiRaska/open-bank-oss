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
    // Redis-backed ApprovalStore for the ADR-0155 four-eyes mechanism (ledger has no other
    // Idempotency-Key/Redis surface today — this is the first Redis dependency in this service).
    implementation(libs.quarkus.redis.client)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation(libs.quarkus.smallrye.fault.tolerance)
    implementation(libs.quarkus.scheduler)

    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-market"))
    implementation(project(":openbank-libs-iso20022"))
    implementation(project(":openbank-libs-runtime"))
    // Shared account-restriction model enforced by the posting fence.
    implementation(project(":openbank-libs-restriction"))

    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation(libs.mockk)
    // Property-based testing of double-entry invariants (ADR-0011 L1 — Kotest property).
    // Declared inline (not in the shared version catalog) so this test-only dependency does not
    // trigger a fleet-wide rebuild; only this service recompiles (path-scoped CI).
    testImplementation("io.kotest:kotest-property:5.9.1")
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
    // Provider-side Pact verification (ADR-0063)
    testImplementation(libs.pact.provider)
    // Consumer-driven contract for the fx-service CNB fixing lookup the daily revaluation makes
    // (#3921): ledger is the CONSUMER of GET /api/v1/fx/rates/{base}/{quote}?source=CNB&asOf=,
    // so this module also generates a pact. Only the provider replay can catch a wrong request
    // shape, and `?asOf=` is exactly that (#2269/#2290).
    testImplementation(libs.pact.consumer)
    // CI infra sweep (#578): isolated PostgreSQL (+ Redpanda for non-in-memory ITs) per JVM.
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.redpanda)
    testImplementation("org.testcontainers:testcontainers-toxiproxy")

    // Shared authz conformance kit (issue #467) — LedgerAuthzConformanceTest pilot migration.
    testImplementation(project(":openbank-libs-testing"))
}

kover {
    currentProject {
        instrumentation {
            // Kover otherwise wires every Test task into koverVerify, so `build` would run these
            // opt-in FINREP replay tasks, which need -Dfinrep.* inputs and fail with
            // "Required value was null". Keep them explicit, like providerPactTest.
            disabledForTestTasks.addAll(
                "historicalFinrepPactTest",
                "controlledFinrepOrderPactTest",
                "hostedHistoricalFinrepPactTest",
                "hostedHistoricalFinrepPublish",
                "transactionSyntheticProviderPactTest",
            )
        }
    }
    reports {
        filters {
            excludes {
                // REST adapters are thin and covered by *ApiIT integration tests; reflection
                // DTOs are trivial data holders. We do NOT exclude @ApplicationScoped: that is
                // the application/use-case layer (LedgerService etc.) — the money logic that
                // MUST count toward the floor. Excluding it measured coverage over domain
                // models/DTOs only and let the floor pass while the orchestration went uncounted.
                annotatedBy("jakarta.ws.rs.Path")
                annotatedBy("io.quarkus.runtime.annotations.RegisterForReflection")
            }
        }
        verify {
            rule {
                bound {
                    minValue = 65
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// Pact: provider verification reads pact files from the shared pacts/ dir (git-pact, ADR-0063).
System.setProperty("pact.rootDir", "${rootProject.projectDir}/pacts")

// Pact rootDir + Pact Broker property forwarding centralised into
// build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
// (ADR-0250 Phase 2, issue #4414) — this module's copy was byte-identical in substance to the
// fleet-standard block, so nothing service-specific remains here.

// Each of these tests needs its own Quarkus profile, and the combined ledger suite has exhausted
// its heap in CI. Each runs in a separate test JVM with the existing verification heap limit.
// The tasks remain included in the aggregate Kover report and check lifecycle.
val isolatedIntegrationTests = mapOf(
    "factoringPostingIntentIT" to "FactoringPostingIntentIT",
    "clusterLockRollbackIT" to "ClusterLockRollbackIT",
    "adjustedCloseHttpIT" to "AdjustedCloseHttpIT",
    "syntheticTransferEvidenceIT" to "SyntheticTransferEvidenceIT",
).map { (taskName, testClass) ->
    tasks.named<Test>("test") {
        exclude("**/$testClass.class")
    }
    tasks.register<Test>(taskName) {
        description = "Run $testClass against the ledger database in an isolated test JVM"
        group = "verification"
        dependsOn(tasks.named("testClasses"))
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter.includeTestsMatching("com.openbank.ledger.integration.$testClass")
        mustRunAfter(tasks.named("test"))
    }
}

tasks.named("check") {
    dependsOn(isolatedIntegrationTests)
}

tasks.withType<Test> {
    // The coverage-instrumented ledger suite runs multiple Quarkus profiles in one JVM.
    // It exhausted 2 GiB in hosted Services CI (#15643). Keep the existing cap for opt-in tests.
    maxHeapSize = if (name == "test") "3g" else "2g"
}

// Mutation testing on the money-path domain (ADR-0063 / ADR-0030 D3). Weekly + manual via
// pitest.yml, advisory — never a per-PR gate. info.solidsoft.pitest 1.19.0 supports Gradle 9.
pitest {
    junit5PluginVersion = "1.2.3"
    targetClasses = setOf("com.openbank.ledger.domain.*")
    targetTests = setOf("com.openbank.ledger.domain.*", "com.openbank.ledger.application.usecase.*")
    // Advisory for now (ADR-0063): the pitest.yml job reports the score and warns below 70%; the
    // Gradle task itself must not fail the run, so the threshold is 0. Raise to block later.
    mutationThreshold = 0
    outputFormats = setOf("XML", "HTML")
    timestampedReports = false
    threads = 4
    excludedClasses = setOf("com.openbank.ledger.domain.*Kt")
}

// Explicit offline replay of one historical FINREP Pact; never changes broker selectors or publishes.
val historicalPactSources = sourceSets.named("providerPactTest")
val historicalFinrepPactTest = tasks.register<Test>("historicalFinrepPactTest") {
    description = "Replay a validated historical FINREP artifact locally; this is not broker verification"
    group = "verification"
    testClassesDirs = historicalPactSources.get().output.classesDirs
    classpath = historicalPactSources.get().runtimeClasspath
    filter.includeTestsMatching("com.openbank.ledger.contract.LedgerHistoricalFinrepProviderVerificationTest")
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    doFirst {
        check(System.getProperty("pact.verifier.publishResults", "false") == "false") {
            "Offline historical replay cannot publish broker results"
        }
        val providerSha = requireNotNull(System.getProperty("finrep.historical.providerSha"))
        require(Regex("[0-9a-f]{40}").matches(providerSha)) { "Provider commit must be a 40-hex SHA" }
        val ancestry = providers.exec {
            workingDir(rootProject.projectDir)
            commandLine("git", "merge-base", "--is-ancestor", providerSha, "origin/main")
            isIgnoreExitValue = true
        }.result.get().exitValue
        check(ancestry == 0) { "Provider commit must be an ancestor of fetched origin/main" }
        val productionDiff = providers.exec {
            workingDir(rootProject.projectDir)
            commandLine("git", "diff", providerSha, "--", "openbank-ledger-service/src/main")
        }.standardOutput.asText.get()
        check(productionDiff.isBlank()) { "Provider production source differs from the attested main commit" }
        for (key in listOf(
            "pactFile",
            "manifestFile",
            "trustedBrokerOriginFile",
            "providerSha",
            "consumerSha",
            "contentSha256",
            "interactionCount",
        )) {
            systemProperty("finrep.historical.$key", requireNotNull(System.getProperty("finrep.historical.$key")))
        }
        systemProperty("finrep.historical.enabled", "true")
        systemProperty("pact.verifier.publishResults", "false")
        // Do not allow filters to turn a full-artifact replay into an accidental partial success.
        systemProperties.keys.removeAll { it.toString().startsWith("pact.filter.") }
    }
    doLast {
        val manifest = groovy.json.JsonSlurper().parse(
            file(System.getProperty("finrep.historical.manifestFile")),
        ) as Map<*, *>
        val expected = requireNotNull(System.getProperty("finrep.historical.interactionCount")).toInt()
        check((manifest["interactionCount"] as Number).toInt() == expected)
        val reports = reports.junitXml.outputLocation.get().asFile.listFiles { f ->
            f.name.startsWith("TEST-") &&
                f.name.endsWith(".xml")
        }
            .orEmpty()
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        var verified = 0
        for (report in reports) {
            val suite = parser.parse(report).documentElement
            for (attribute in listOf("failures", "errors", "skipped")) {
                check(suite.getAttribute(attribute).toInt() == 0) {
                    "Historical replay has failures or skipped interactions"
                }
            }
            verified += suite.getAttribute("tests").toInt()
        }
        check(expected > 0 && verified == expected) {
            "Historical replay did not verify the exact artifact interaction count"
        }
        logger.lifecycle(
            "Offline historical FINREP replay verified $verified interactions; no broker verification was published",
        )
    }
}

// Controlled loopback lineage plus real provider HTTP/Postgres; run once for each direction.
tasks.register<Test>("controlledFinrepOrderPactTest") {
    group = "verification"
    testClassesDirs = historicalPactSources.get().output.classesDirs
    classpath = historicalPactSources.get().runtimeClasspath
    filter.includeTestsMatching("com.openbank.ledger.contract.LedgerControlledFinrepOrderProviderVerificationTest")
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    doFirst {
        check(System.getProperty("pact.verifier.publishResults", "false") == "false")
        systemProperty("pact.verifier.publishResults", "false")
        systemProperty("finrep.order.enabled", "true")
        for (key in listOf(
            "direction",
            "historicalFile",
            "historicalDigest",
            "historicalConsumer",
            "currentConsumer",
            "currentFile",
            "currentDigest",
            "providerSha",
        )) {
            systemProperty("finrep.order.$key", requireNotNull(System.getProperty("finrep.order.$key")))
        }
        systemProperties.keys.removeAll { it.toString().startsWith("pact.filter.") }
    }
    doLast {
        val reports = reports.junitXml.outputLocation.get().asFile.listFiles {
            it.name.startsWith("TEST-") &&
                it.name.endsWith(".xml")
        }.orEmpty()
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        var count = 0
        for (report in reports) {
            val suite = parser.parse(report).documentElement
            for (attribute in listOf("failures", "errors", "skipped")) check(suite.getAttribute(attribute).toInt() == 0)
            count += suite.getAttribute("tests").toInt()
        }
        check(count == 14) { "Controlled replay must verify all 3 historical and 11 current interactions" }
        val outcomes = groovy.json.JsonSlurper().parse(file("build/controlled-finrep-order-outcomes.json")) as List<*>
        val versions =
            listOf(
                System.getProperty("finrep.order.historicalConsumer"),
                System.getProperty("finrep.order.currentConsumer"),
            )
        val expectedKeys = listOf(versions[0] to 3, versions[1] to 11).let {
            if (System.getProperty("finrep.order.direction") == "historical-first") it else it.reversed()
        }.flatMap { (version, size) -> (0 until size).map { index -> version to index } }
        check(
            outcomes.map {
                val row = it as Map<*, *>
                row["consumerSha"] to (row["index"] as Number).toInt()
            } ==
                expectedKeys,
        )
        val cases = reports.flatMap { report ->
            val nodes = parser.parse(report).documentElement.getElementsByTagName("testcase")
            (0 until nodes.length).map { (nodes.item(it) as org.w3c.dom.Element).getAttribute("name") }
        }
        check(outcomes.map { "${(it as Map<*, *>)["consumerSha"]}:${it["index"]}:${it["description"]}" } == cases)
        check(outcomes.all { (it as Map<*, *>)["passed"] == true })
    }
}

// Hosted historical verification and post-run publication remain distinct opt-in tasks.
for ((taskName, testClass) in listOf(
    "hostedHistoricalFinrepPactTest" to
        "com.openbank.ledger.contract.LedgerHostedHistoricalFinrepProviderVerificationTest",
    "hostedHistoricalFinrepPublish" to "com.openbank.ledger.fixtures.HostedHistoricalFinrepPublishTest",
)) {
    tasks.register<Test>(taskName) {
        group = "verification"
        testClassesDirs = historicalPactSources.get().output.classesDirs
        classpath = historicalPactSources.get().runtimeClasspath
        filter.includeTestsMatching(testClass)
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
        systemProperty("pact.verifier.publishResults", "false")
        systemProperty("finrep.hosted.enabled", "true")
        doFirst {
            check(System.getProperty("pact.verifier.publishResults", "false") == "false")
            if (taskName == "hostedHistoricalFinrepPublish") {
                check(System.getenv("FINREP_PUBLICATION_ENABLED") == "true")
                check(System.getenv("GITHUB_RUN_ATTEMPT") == "1")
            }
            systemProperties.keys.removeAll { it.toString().startsWith("pact.filter.") }
        }
        doLast {
            val xmlFiles = reports.junitXml.outputLocation.get().asFile.listFiles {
                it.name.startsWith("TEST-") &&
                    it.name.endsWith(".xml")
            }.orEmpty()
            check(xmlFiles.size == 1)
            val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder()
            val suite = parser.parse(xmlFiles.single()).documentElement
            check(suite.getAttribute("name") == testClass)
            for (attribute in listOf("failures", "errors", "skipped")) check(suite.getAttribute(attribute).toInt() == 0)
            val expectedCount = if (taskName ==
                "hostedHistoricalFinrepPublish"
            ) {
                1
            } else {
                requireNotNull(System.getenv("FINREP_INTERACTION_COUNT")).toInt()
            }
            check(suite.getAttribute("tests").toInt() == expectedCount)
        }
    }
}

// The selected snapshot is local and digest-bound; this task cannot publish a Broker result.
tasks.register<Test>("transactionSyntheticProviderPactTest") {
    group = "verification"
    testClassesDirs = historicalPactSources.get().output.classesDirs
    classpath = historicalPactSources.get().runtimeClasspath
    val verifierClass = "com.openbank.ledger.contract.LedgerTransactionSyntheticProviderVerificationTest"
    filter.includeTestsMatching(verifierClass)
    include("**/LedgerTransactionSyntheticProviderVerificationTest.class")
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    systemProperty("transaction.synthetic.pact.enabled", "true")
    systemProperty("pact.verifier.publishResults", "false")
    doFirst {
        check(System.getProperty("pact.verifier.publishResults", "false") == "false")
        systemProperties.keys.removeAll { it.toString().startsWith("pact.filter.") }
        for (input in listOf("transaction.synthetic.pact.file", "transaction.synthetic.pact.sha256")) {
            systemProperty(input, requireNotNull(System.getProperty(input)))
        }
    }
    doLast {
        val report = reports.junitXml.outputLocation.get().asFile.resolve("TEST-$verifierClass.xml")
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        val suite = parser.parse(report).documentElement
        check(suite.getAttribute("name") == verifierClass && suite.getAttribute("tests") == "2")
        for (attribute in listOf("failures", "errors", "skipped")) check(suite.getAttribute(attribute) == "0")
    }
}

// Run the opt-in close verifier on an isolated instance, outside the application's migration set.
// The verifier is intentionally outside Flyway. Ship only test copies to the test classpath.
tasks.named<ProcessResources>("processTestResources") {
    from("sandbox/adjusted-close") {
        include("install.sql", "fixture-roles.sql", "fixture.sql")
        into("adjusted-close")
    }
}

val adjustedCloseTest by tasks.registering(Exec::class) {
    group = "verification"
    workingDir(projectDir)
    commandLine("bash", "sandbox/adjusted-close/test.sh")
}

tasks.named("check") {
    dependsOn(adjustedCloseTest)
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
    id("org.openapi.generator") version "7.24.0"
}

val generatedCatalogServer = layout.buildDirectory.dir("generated/openapi/catalog-server")

openApiGenerate {
    generatorName.set("kotlin-server")
    inputSpec.set(layout.projectDirectory.file("src/main/resources/openapi.yaml").asFile.absolutePath)
    outputDir.set(generatedCatalogServer.get().asFile.absolutePath)
    cleanupOutput.set(true)
    apiPackage.set("com.openbank.productcatalog.generated.api")
    modelPackage.set("com.openbank.productcatalog.generated.model")
    packageName.set("com.openbank.productcatalog.generated")
    library.set("jaxrs-spec")
    configOptions.set(
        mapOf(
            "interfaceOnly" to "true",
            "returnResponse" to "true",
            "useCoroutines" to "true",
            "useJakartaEe" to "true",
            "useBeanValidation" to "false",
            "useTags" to "true",
            "sourceFolder" to "src/main/kotlin",
        ),
    )
    globalProperties.set(
        mapOf(
            "apis" to "CatalogV2,CatalogEvents",
            "models" to listOf(
                "EligibilityRule",
                "IrSignature",
                "LintProductIrRequest",
                "LintProductIrResponse",
                "ProductIrProblem",
                "EligibilityOperator",
                "ApiError",
                "CatalogEvent",
                "CatalogEventPage",
                "CatalogSchema",
                "CatalogValidationProblem",
                "MarketContext",
                "Offering",
                "OfferingLegalTerms",
                "LegalPriceRule",
                "JurisdictionLegalTerms",
                "JurisdictionRequirement",
                "OfferingRelationship",
                "OfferingRequest",
                "PriceComponent",
                "ProductRevision",
                "PublishRequest",
                "PublishSimulationAcknowledgement",
                "RevisionApprovalPolicy",
                "RevisionApprovalRole",
                "RevisionRequest",
                "RevisionContent",
                "SchemaRef",
                "SchemaViolation",
                "Specification",
                "SpecificationRequest",
                "ValidateCatalogResponse",
                "ValidateCatalogRequest",
            ).joinToString(","),
            "apiDocs" to "false",
            "modelDocs" to "false",
            "apiTests" to "false",
            "modelTests" to "false",
        ),
    )
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(generatedCatalogServer.map { it.dir("src/main/kotlin") })
}

tasks.named("compileKotlin") {
    dependsOn(tasks.named("openApiGenerate"))
}

tasks.configureEach {
    if (name == "detekt" || name.startsWith("runKtlint")) {
        dependsOn(tasks.named("openApiGenerate"))
    }
}

dependencies {
    implementation(project(":openbank-libs-market"))
    // ADR-0352 §11.4 repricing backtest: the production interest arithmetic the replay evaluates with.
    implementation(project(":openbank-libs-finance"))
    // Resource-server auth (issue #401): validate caller tokens for @Authenticated / @RolesAllowed.
    // The @Authorize interceptor, Roles and the Authorize annotation already arrive transitively via
    // :openbank-libs (which api-exports :openbank-libs-runtime + :openbank-libs-domain).
    implementation(libs.jackson.module.kotlin)
    implementation(libs.jackson.datatype.jsr310)
    implementation("com.networknt:json-schema-validator:1.5.9")

    // Persistence: reactive Panache + Postgres + Flyway, the fleet standard (ADR-0009/0105 P1).
    // openbank-libs is built on reactive Panache, so a service that depends on it must use reactive
    // too — a blocking ORM cannot index the libs reactive entities (JandexScavenger fails at build).
    // The Mutiny results are bridged to the suspend repository port via the coroutine adapter.
    implementation(libs.quarkus.hibernate.reactive.panache)
    implementation(libs.quarkus.hibernate.reactive.panache.base)
    implementation(libs.quarkus.reactive.pg.client)
    implementation(libs.quarkus.jdbc.postgresql) // Flyway runs migrations over JDBC
    implementation(libs.quarkus.flyway)
    implementation(libs.quarkus.scheduler)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.reactive)

    implementation(project(":openbank-libs"))

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.mockk)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)

    // Shared Testcontainers resource kit (issue #467) — pilot migration off the local
    // PostgresTestResource.kt copy.
    testImplementation(project(":openbank-libs-testing"))

    // Provider replay plus the Product Studio v2 consumer contract (ADR-0063 git-pact).
    testImplementation(libs.pact.provider)
    testImplementation(libs.pact.consumer)
}

// Pact: provider verification reads pact files from the shared pacts/ dir (git-pact, ADR-0063).
// Set on the test JVM fork, not the Gradle daemon — System.setProperty would not propagate.
tasks.withType<Test> {
    // This module deliberately boots the default, empty standalone, insurance-only and
    // banking-compatibility Quarkus profiles in one CI task. Quarkus retains augmentation
    // metadata between profile restarts, so Gradle's 512 MiB test-worker default exhausts the
    // heap before the standalone boot proofs execute. This changes test infrastructure only.
    //
    // 1536m -> 2g with the publish simulation gate (ADR-0352 §11.4, #18794). At 1536m the full :test
    // died twice in CI with `Java heap space`, thrown inside QuarkusClassLoader during a test-profile
    // boot (a small allocation into a full heap), and #18786 hit the same OOM once without the gate.
    // Measured in one test JVM: ~860-900 MB is retained after a full GC before any test logic runs
    // (coverage agent data, ~386 MB of byte[], three Jandex indexes), and a gate run adds only ~1-3 MB
    // live after any GC while allocating ~1 GB that is collectable. So the gate does not retain
    // memory; the suite's boot metadata does, and every publish in it now churns more. The next
    // profile added here should count boots (or fork per profile) rather than raise this again.
    maxHeapSize = "2g"
    inputs.files(rootProject.fileTree("openbank-products/ir") { include("*.json") })
        .withPropertyName("catalogProductIrReferenceFixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val keycloakDockerfile = rootProject.file("openbank-infra/docker/keycloak/Dockerfile")
    inputs.file(keycloakDockerfile)
        .withPropertyName("catalogKeycloakImage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("openbank.test.keycloak-dockerfile", keycloakDockerfile.absolutePath)

    // Pact rootDir + Pact Broker property forwarding centralised into
    // build-logic/src/main/kotlin/openbank.quarkus-service.gradle.kts's `tasks.withType<Test>().configureEach { }`
    // (ADR-0250 Phase 2, issue #4414) — only the maxHeapSize override above is service-specific.
}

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
                    minValue = 90 // measured 95.4% (1315/1379) at introduction
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

// ADR-0405: the jurisdiction packs that own statutory product terms ship inside the image, so the
// catalog validates legally bound offerings and studio shows the terms from ONE source. Derived
// from openbank-libs/governance/legal-process at build time — never hand-edit a copy here.
tasks.named<Copy>("processResources") {
    from(rootProject.file("openbank-libs/governance/legal-process")) {
        include("*.json")
        into("legal-packs")
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
}

// ADR-0388: the trace-contract IT boots a second Quarkus app in the test fork; on the Gradle
// default ~512 MiB heap that OOMed fleet-wide (2026-11-18). Statement-service convention (#16805).
tasks.test {
    maxHeapSize = "2g"
    // AdminElevationBootTest starts the packaged application as its own process (ADR-0406 D5).
    dependsOn("quarkusBuild")
    systemProperty(
        "openbank.test.quarkus-run-jar",
        layout.buildDirectory.file("quarkus-app/quarkus-run.jar").get().asFile.absolutePath,
    )
}

dependencies {
    // Blocking JDBC on purpose: the importer stores signed originals of up to 25 MiB as BYTEA and
    // never holds a connection across an ISDS HTTP call (each store step opens its own).
    implementation(libs.quarkus.agroal)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.flyway)
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation(libs.quarkus.scheduler)
    // Trace contracts (*TraceContractIT) and platform observability: the OTel extension produces
    // the HTTP/JDBC spans the evidence matrix records per ADR-0273.
    implementation(libs.quarkus.opentelemetry)
    // §304c(1) court notifications: consumes account-service protected-account events (#18099).
    implementation(libs.quarkus.smallrye.kafka)
    // CMS (CAdES) signature + RFC 3161 timestamp verification of ISDS signed originals.
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.bouncycastle.bcpkix)
    // WORM evidence: S3 Object Lock (COMPLIANCE) adapter for sent and received legal evidence.
    implementation(libs.aws.sdk.s3)
    // Shared PDP (@Authorize, ADR-0034) and DomainMetrics workflow liveness (ADR-0237).
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))
    // ADR-0397 D2: the shared Restriction type + RevisionGuard; Kafka snapshot producer and the
    // ledger fence client under the service's own Keycloak identity (#16324).
    implementation(project(":openbank-libs-restriction"))
    implementation(libs.quarkus.smallrye.kafka)
    implementation(libs.quarkus.rest.client.reactive)
    implementation(libs.quarkus.rest.client.reactive.jackson)
    implementation(libs.quarkus.oidc.client.reactive.filter)

    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation(libs.pact.provider)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.smallrye.reactive.messaging.inmemory)
    testImplementation(libs.wiremock.standalone)
}

// providerPactTest recompiles classes from src/test/kotlin as a separate compilation. Match the
// ordinary test compilation's friend access so those tests can use main's internal fixtures.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileProviderPactTestKotlin") {
    friendPaths.from(sourceSets.main.get().output.classesDirs)
}

tasks.withType<Test>().configureEach {
    // The additional verifier/relay profiles boot Quarkus twice more; the default 512m fork OOMs.
    // Keep this per-module, as in the other suites with repeated profile restarts.
    maxHeapSize = "2g"
    val keycloakDockerfile = rootProject.file("openbank-infra/docker/keycloak/Dockerfile")
    val opaBundle = rootProject.file("openbank-infra/gitops/components/legal-process/legal-process-opa-bundle.yaml")
    val legalDeployment = rootProject.file("openbank-infra/gitops/components/legal-process/legal-process-service.yaml")
    inputs.files(keycloakDockerfile, opaBundle, legalDeployment).withPropertyName("legalSecurityInfrastructure")
    systemProperty("openbank.test.keycloak-dockerfile", keycloakDockerfile.absolutePath)
    systemProperty("openbank.test.opa-bundle", opaBundle.absolutePath)
    systemProperty("openbank.test.legal-deployment", legalDeployment.absolutePath)
    val ledgerConfig = rootProject.file("openbank-ledger-service/src/main/resources/application.yaml")
    inputs.files(ledgerConfig).withPropertyName("ledgerRestrictionConfig")
    systemProperty("openbank.test.ledger-config", ledgerConfig.absolutePath)
}

kover {
    reports {
        verify {
            rule {
                bound {
                    // Introduction floor (ADR-0020), ratchet-only from here.
                    minValue = 60
                    coverageUnits = kotlinx.kover.gradle.plugin.dsl.CoverageUnit.LINE
                }
            }
        }
    }
}

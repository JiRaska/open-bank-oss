// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

plugins {
    id("openbank.quarkus-service")
}

dependencies {
    // Blocking JDBC on purpose: the importer stores signed originals of up to 25 MiB as BYTEA and
    // never holds a connection across an ISDS HTTP call (each store step opens its own).
    implementation(libs.quarkus.agroal)
    implementation(libs.quarkus.jdbc.postgresql)
    implementation(libs.quarkus.flyway)
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation(libs.quarkus.scheduler)
    // CMS (CAdES) signature + RFC 3161 timestamp verification of ISDS signed originals.
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.bouncycastle.bcpkix)
    // WORM evidence: S3 Object Lock (COMPLIANCE) adapter for sent and received legal evidence.
    implementation(libs.aws.sdk.s3)
    // Shared PDP (@Authorize, ADR-0034) and DomainMetrics workflow liveness (ADR-0237).
    implementation(project(":openbank-libs-domain"))
    implementation(project(":openbank-libs-runtime"))

    testImplementation(project(":openbank-libs-testing"))
    testImplementation(libs.quarkus.test.security)
    testImplementation(libs.quarkus.test.security.oidc)
    testImplementation(libs.pact.provider)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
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

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// openbank-markets (ADR-0394 D7): the Market as Code CONTENT module. A market manifest is a bill of
// materials: per licensed entity and host market it pins signed domain-pack references and the offering
// axes it narrows to. It holds no domain rules and never rehashes a referenced pack. A released
// component (version.txt), so every manifest change has a release and a changelog entry.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kover)
    id("openbank.static-analysis")
    id("openbank.dependency-vulnerability-pins")
    id("openbank.cyclonedx-verification")
    id("openbank.packaged-library-sbom")
    `java-library`
}

group = "com.openbank"
version = file("version.txt").readText().trim()

repositories {
    maven("https://maven-central.storage-download.googleapis.com/maven2/")
    mavenCentral()
}

dependencies {
    api(project(":openbank-libs-domain"))
    api(project(":openbank-libs-market"))

    // In-repo resolution of the referenced packs' own hashes, each with its family's own algorithm.
    testImplementation(project(":openbank-libs-lending"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // The in-repo pack resolver reads sibling modules' shipped artefacts relative to the module root.
    workingDir = projectDir
}

kotlin {
    jvmToolchain(25)
    compilerOptions { freeCompilerArgs.addAll("-Xjsr305=strict") }
}

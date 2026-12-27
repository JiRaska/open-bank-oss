// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// For libraries that cannot import the Quarkus BOM (that would constrain their consumers) and
// therefore spell versions as literals. A literal does not move with a platform bump and nothing
// fails to compile when it drifts, so compare the declarations with the BOM's POM.
//
// A declared version must equal the fleet force() pin if there is one, otherwise the BOM's managed
// version, and a force() pin must not be below the BOM. Each deviation needs a named exception.
// Not checked: coordinates the BOM does not manage and that have no pin, and org.jetbrains.kotlin at
// the catalog's `kotlin` version. The types and the decision live in com/openbank/buildlogic.

import com.openbank.buildlogic.BomAlignmentExtension
import com.openbank.buildlogic.VerifyBomAlignment

val bomAlignment = extensions.create<BomAlignmentExtension>("bomAlignment")
val versionCatalog = the<VersionCatalogsExtension>().named("libs")

val quarkusBomPom: Configuration = configurations.create("quarkusBomPom") {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    val quarkus = versionCatalog.findVersion("quarkus").get().requiredVersion
    quarkusBomPom("io.quarkus.platform:quarkus-bom:$quarkus@pom")
}

// Fleet pins the BOM has overtaken, each with the BOM version the gap was accepted against, so a
// further platform bump fails again. Raising a pin changes what services run: separate work.
val fleetPinsBelowBom: Map<String, String> =
    listOf(
        "buffer", "codec", "codec-dns", "codec-http", "codec-http2", "codec-haproxy", "codec-socks", "common",
        "handler", "handler-proxy", "resolver", "resolver-dns", "transport", "transport-classes-epoll",
        "transport-classes-kqueue", "transport-native-epoll", "transport-native-kqueue",
        "transport-native-unix-common",
    ).associate { "io.netty:netty-$it:4.1.139.Final" to "4.1.140.Final" } +
        ("org.postgresql:postgresql:42.7.13" to "42.7.14")

val declaringConfigurations = setOf(
    "api",
    "implementation",
    "compileOnly",
    "compileOnlyApi",
    "runtimeOnly",
    "testImplementation",
    "testCompileOnly",
    "testRuntimeOnly",
)

val verifyBomAlignment = tasks.register<VerifyBomAlignment>("verifyBomAlignment") {
    group = "verification"
    description = "Fails when a hard-coded library version differs from what the Quarkus BOM manages."
    bomPom.from(quarkusBomPom)
    declared.set(
        provider {
            configurations.filter { it.name in declaringConfigurations }.flatMap { configuration ->
                configuration.dependencies.withType(ExternalDependency::class.java)
                    .map { "${it.group}:${it.name}:${it.version}" to it.version } +
                    configuration.dependencyConstraints.map { "${it.group}:${it.name}:${it.version}" to it.version }
            }.filter { !it.second.isNullOrBlank() }.map { it.first }.toSet()
        },
    )
    forced.set(
        provider {
            configurations.getByName("compileClasspath").resolutionStrategy.forcedModules
                .map { "${it.group}:${it.name}:${it.version}" }.toSet()
        },
    )
    exceptions.set(bomAlignment.exceptions)
    pinsBelowBom.set(fleetPinsBelowBom)
    kotlinVersion.set(versionCatalog.findVersion("kotlin").get().requiredVersion)
}

tasks.named("check") {
    dependsOn(verifyBomAlignment)
}

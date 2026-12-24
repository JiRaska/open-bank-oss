// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

// For libraries that cannot import the Quarkus BOM (that would constrain their consumers) and
// therefore spell versions as literals. A literal does not move with a platform bump and nothing
// fails to compile when it drifts, so compare the declarations with the BOM's POM.
//
// A declared version must equal the fleet force() pin if there is one, otherwise the BOM's managed
// version, and a force() pin must not be below the BOM. Each deviation needs a named exception.
// Not checked: coordinates the BOM does not manage and that have no pin, and org.jetbrains.kotlin,
// whose version follows the compiler (and whose stdlib the Kotlin plugin adds by itself).

import javax.xml.parsers.DocumentBuilderFactory

abstract class BomAlignmentExtension {
    /** "group:artifact:version" to the reason it must differ. An unused entry fails the check. */
    abstract val exceptions: MapProperty<String, String>
}

abstract class VerifyBomAlignment : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bomPom: ConfigurableFileCollection

    @get:Input
    abstract val declared: SetProperty<String>

    @get:Input
    abstract val forced: SetProperty<String>

    @get:Input
    abstract val pinsBelowBom: MapProperty<String, String>

    @get:Input
    abstract val exceptions: MapProperty<String, String>

    @TaskAction
    fun verify() {
        val managed = managedVersions()
        check(managed.isNotEmpty()) { "No managed versions read from ${bomPom.singleFile}" }
        val pins = forced.get().associate { it.substringBeforeLast(':') to it.substringAfterLast(':') }
        val checked = declared.get().sorted().mapNotNull { gav ->
            val module = gav.substringBeforeLast(':')
            if (module.startsWith("org.jetbrains.kotlin:")) return@mapNotNull null
            (pins[module] ?: managed[module])?.let { gav to it }
        }
        check(checked.isNotEmpty()) { "No hard-coded declaration to compare: the check would pass on nothing" }
        val drift = checked.filter { (gav, expected) -> gav.substringAfterLast(':') != expected }.toMap()
        val low = pins.filter { (module, pin) -> managed[module]?.let { older(pin, it) } == true }
            .map { (module, pin) -> "$module:$pin" }

        val problems = drift.filterKeys { it !in exceptions.get() }
            .map { (gav, expected) -> "$gav, expected $expected" } +
            low.filter { it !in pinsBelowBom.get() }
                .map { "fleet pin $it is below the BOM's ${managed[it.substringBeforeLast(':')]}" } +
            (exceptions.get().keys - drift.keys).map { "unused exception, remove it: $it" } +
            (pinsBelowBom.get().keys - low.toSet()).map { "unused low-pin exception, remove it: $it" }
        check(problems.isEmpty()) {
            "Versions out of line with the Quarkus BOM or the fleet pins (never downgrade to fix):\n" +
                problems.sorted().joinToString("\n") { "  $it" }
        }
    }

    /** Compares the numeric parts only; qualifiers such as Final or -jre are ignored. */
    private fun older(left: String, right: String): Boolean {
        fun parts(version: String) = Regex("\\d+").findAll(version).map { it.value.toBigInteger() }.toList()
        val a = parts(left)
        val b = parts(right)
        val differing = (0 until maxOf(a.size, b.size)).firstOrNull {
            a.getOrElse(it) { java.math.BigInteger.ZERO } != b.getOrElse(it) { java.math.BigInteger.ZERO }
        } ?: return false
        return a.getOrElse(differing) { java.math.BigInteger.ZERO } <
            b.getOrElse(differing) { java.math.BigInteger.ZERO }
    }

    private fun managedVersions(): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder().parse(bomPom.singleFile).getElementsByTagName("dependency")
        return (0 until nodes.length).associate { i ->
            val element = nodes.item(i) as org.w3c.dom.Element
            fun text(tag: String) = element.getElementsByTagName(tag).item(0)?.textContent?.trim().orEmpty()
            "${text("groupId")}:${text("artifactId")}" to text("version")
        }
    }
}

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

// Fleet pins the BOM has overtaken. Raising them changes what services run, so it is separate work.
val fleetPinsBelowBom: Map<String, String> =
    listOf(
        "buffer", "codec", "codec-dns", "codec-http", "codec-http2", "codec-haproxy", "codec-socks", "common",
        "handler", "handler-proxy", "resolver", "resolver-dns", "transport", "transport-classes-epoll",
        "transport-classes-kqueue", "transport-native-epoll", "transport-native-kqueue",
        "transport-native-unix-common",
    ).associate { "io.netty:netty-$it:4.1.139.Final" to "pin predates the platform's 4.1.140" } +
        ("org.postgresql:postgresql:42.7.13" to "pin predates the platform's 42.7.14")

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
}

tasks.named("check") {
    dependsOn(verifyBomAlignment)
}

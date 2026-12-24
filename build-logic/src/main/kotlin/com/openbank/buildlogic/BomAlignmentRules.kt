// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.buildlogic

/** The decision of verifyBomAlignment, free of Gradle types. */
data class BomAlignmentInputs(
    /** "group:artifact" to the version the BOM manages. */
    val managed: Map<String, String>,
    /** "group:artifact:version" as declared by the module. */
    val declared: Set<String>,
    /** "group:artifact" to the force() version. */
    val pins: Map<String, String>,
    /** Declarations that may differ, to the reason. */
    val exceptions: Map<String, String>,
    /** "group:artifact:pin" below the BOM, to the BOM version the gap was accepted against. */
    val acceptedLowPins: Map<String, String>,
    val kotlinVersion: String,
)

fun bomAlignmentProblems(inputs: BomAlignmentInputs): List<String> = with(inputs) {
    val checked = declared.sorted().mapNotNull { gav ->
        val module = gav.substringBeforeLast(':')
        // Kotlin follows the compiler, not the BOM; the plugin also adds stdlib at that version by itself.
        val kotlin = module.startsWith("org.jetbrains.kotlin:")
        if (kotlin && gav.substringAfterLast(':') == kotlinVersion) return@mapNotNull null
        (pins[module] ?: managed[module]?.let { if (kotlin) kotlinVersion else it })?.let { gav to it }
    }
    if (checked.isEmpty()) return listOf("no hard-coded declaration to compare: the check would pass on nothing")
    val drift = checked.filter { (gav, expected) -> gav.substringAfterLast(':') != expected }.toMap()
    val low = pins.filter { (module, pin) -> managed[module]?.let { older(pin, it) } == true }
        .map { (module, pin) -> "$module:$pin" to managed.getValue(module) }
        .toMap()

    val unlisted = drift.filterKeys { it !in exceptions }.map { (gav, expected) -> "$gav, expected $expected" }
    val lowProblems = low.mapNotNull { (pin, bom) ->
        when (acceptedLowPins[pin]) {
            bom -> null
            null -> "fleet pin $pin is below the BOM's $bom"
            else -> "fleet pin $pin was accepted against BOM ${acceptedLowPins[pin]}, the BOM now manages $bom"
        }
    }
    val unused = (exceptions.keys - drift.keys).map { "unused exception, remove it: $it" } +
        (acceptedLowPins.keys - low.keys).map { "unused low-pin exception, remove it: $it" }
    (unlisted + lowProblems + unused).sorted()
}

/** Compares the leading dot-separated numbers; whatever follows them (Final, -jre, -RC2) is ignored. */
private fun older(left: String, right: String): Boolean {
    fun parts(version: String) =
        Regex("^\\d+(\\.\\d+)*").find(version)?.value?.split('.')?.map { it.toBigInteger() }.orEmpty()
    val a = parts(left)
    val b = parts(right)
    for (i in 0 until maxOf(a.size, b.size)) {
        val order = a.getOrElse(i) { java.math.BigInteger.ZERO }.compareTo(b.getOrElse(i) { java.math.BigInteger.ZERO })
        if (order != 0) return order < 0
    }
    return false
}

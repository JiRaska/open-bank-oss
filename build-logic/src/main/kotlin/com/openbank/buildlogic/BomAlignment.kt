// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element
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
    abstract val kotlinVersion: Property<String>

    @get:Input
    abstract val exceptions: MapProperty<String, String>

    @TaskAction
    fun verify() {
        val managed = managedVersions()
        check(managed.isNotEmpty()) { "No managed versions read from ${bomPom.singleFile}" }
        val problems = bomAlignmentProblems(
            BomAlignmentInputs(
                managed = managed,
                declared = declared.get(),
                pins = forced.get().associate { it.substringBeforeLast(':') to it.substringAfterLast(':') },
                exceptions = exceptions.get(),
                acceptedLowPins = pinsBelowBom.get(),
                kotlinVersion = kotlinVersion.get(),
            ),
        )
        check(problems.isEmpty()) {
            "Versions out of line with the Quarkus BOM or the fleet pins (never downgrade to fix):\n" +
                problems.joinToString("\n") { "  $it" }
        }
    }

    private fun managedVersions(): Map<String, String> {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val nodes = factory.newDocumentBuilder().parse(bomPom.singleFile).getElementsByTagName("dependency")
        return (0 until nodes.length).associate { i ->
            val element = nodes.item(i) as Element
            fun text(tag: String) = element.getElementsByTagName(tag).item(0)?.textContent?.trim().orEmpty()
            "${text("groupId")}:${text("artifactId")}" to text("version")
        }
    }
}

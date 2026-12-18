// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.it

import org.yaml.snakeyaml.Yaml
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** Projects the deployment to the image consumed by the SCA OPA test resource. */
fun main(args: Array<String>) {
    val deployment = Path.of(args[0])
    val output = Path.of(args[1])
    val yaml = deployment.readText()
    val rollout = Yaml().loadAll(yaml).filterIsInstance<Map<*, *>>().single { it["kind"] == "Rollout" }
    val containers = rollout.child("spec").child("template").child("spec")["containers"] as List<*>
    val image = containers.filterIsInstance<Map<*, *>>().single { it["name"] == "opa" }["image"] as String
    require(image.isNotBlank()) { "OPA image must not be blank" }
    output.parent.createDirectories()
    output.writeText(image)
}

private fun Map<*, *>.child(key: String): Map<*, *> = get(key) as Map<*, *>

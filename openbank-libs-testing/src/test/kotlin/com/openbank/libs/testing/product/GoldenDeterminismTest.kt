// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.testing.product

import com.openbank.libs.product.ir.InstructionCanonical
import com.openbank.libs.product.ir.IrJson
import com.openbank.libs.product.ir.IrVersion
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductIrParser
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * ADR-0352 §8 determinism gate (`product-ir-determinism`), JVM half: every golden scenario is run
 * twice in this one JVM and the canonical instruction bytes — hash included — must be identical.
 * The cross-`irVersion` half compares the set under both supported versions against the documented
 * equivalence table (identical for 1 -> 2).
 */
class GoldenDeterminismTest {

    private val runner = GoldenScenarioRunner()

    @TestFactory
    fun `two runs in one JVM are byte-identical`() = GoldenScenarios.names().map { name ->
        DynamicTest.dynamicTest(name) {
            val scenario = GoldenScenarios.load(name)
            val first = runner.run(scenario).map { InstructionCanonical.write(it.instructions) }
            val second = runner.run(scenario).map { InstructionCanonical.write(it.instructions) }
            assertThat(second).isEqualTo(first)
            // The revision itself re-parses to the same canonical bytes and hash.
            val reparsed = ProductIrParser.parse(ProductIrCanonical.canonicalJson(scenario.revision))
            assertThat(reparsed.revisionHash).isEqualTo(scenario.revision.revisionHash)
        }
    }

    /**
     * The cross-`irVersion` half, row (1, 2) of the equivalence table in
     * `check-product-ir-determinism.py`: IR v2 is v1 plus opt-in keys (#14210), so a v1 golden re-tagged
     * as v2 with none of them must emit the same canonical instructions once `irVersion` and
     * `revisionHash` are mapped back. Intentional v2 differences live in v2 goldens of their own.
     */
    @TestFactory
    fun `every golden re-tagged as the newer irVersion is identical`(): List<DynamicTest> {
        assertThat(IrVersion.SUPPORTED).containsExactlyInAnyOrder(IrVersion.V1, IrVersion.V2)
        val v1Goldens = GoldenScenarios.names()
            .map { GoldenScenarios.load(it) }
            .filter { it.revision.irVersion == IrVersion.V1 }
        assertThat(v1Goldens).isNotEmpty()
        return v1Goldens.map { scenario ->
            DynamicTest.dynamicTest("${scenario.name} re-tagged as v2") {
                @Suppress("UNCHECKED_CAST")
                val tree = IrJson.parse(ProductIrCanonical.canonicalJson(scenario.revision)) as Map<String, Any?>
                val v2 = ProductIrParser.fromTree(tree + ("irVersion" to IrVersion.V2))
                val older = runner.run(scenario).map { InstructionCanonical.write(it.instructions) }
                val newer = runner.run(scenario.copy(revision = v2)).map {
                    assertThat(it.instructions)
                        .allMatch { i -> i.irVersion == IrVersion.V2 && i.revisionHash == v2.revisionHash }
                    InstructionCanonical.write(it.instructions)
                        .replace("\"irVersion\":${IrVersion.V2}", "\"irVersion\":${IrVersion.V1}")
                        .replace(v2.revisionHash, scenario.revision.revisionHash)
                }
                assertThat(newer).isEqualTo(older)
            }
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain.bia

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.time.Instant

class DependencyGraphTest {
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private fun node(id: String, type: DependencyType) = DependencyNode(id, type, id)
    private fun edge(from: String, to: String, verified: Boolean = true, until: Instant? = null) =
        Dependency(from, to, now.minusSeconds(1), until, "source", verified)

    @Test
    fun `finds affected functions through cycles and separates unverified paths`() {
        val graph = DependencyGraph(
            listOf(
                node("f1", DependencyType.BUSINESS_FUNCTION),
                node("f2", DependencyType.BUSINESS_FUNCTION),
                node("service", DependencyType.SERVICE),
                node("vendor", DependencyType.PROVIDER),
            ),
            listOf(
                edge("f1", "service"),
                edge("f2", "service", false),
                edge("service", "vendor"),
                edge("vendor", "service"),
            ),
            now,
            GraphCoverage.UNKNOWN,
        )
        val result = graph.affectedBy("vendor")
        assertEquals(setOf("f1"), result.affectedFunctions)
        assertEquals(setOf("f2"), result.uncertainFunctions)
    }

    @Test
    fun `expired edges do not affect a point in time and missing nodes mark uncertainty`() {
        val graph = DependencyGraph(
            listOf(node("f", DependencyType.BUSINESS_FUNCTION), node("vendor", DependencyType.PROVIDER)),
            listOf(edge("f", "missing"), edge("missing", "vendor"), edge("f", "vendor", until = now)),
            now,
            GraphCoverage.UNKNOWN,
        )
        val result = graph.affectedBy("vendor")
        assertEquals(emptySet<String>(), result.affectedFunctions)
        assertEquals(setOf("f"), result.uncertainFunctions)
        assertEquals(setOf("missing"), result.unresolvedNodeIds)
        assertEquals(GraphCoverage.INCOMPLETE, result.coverage)
    }

    @Test
    fun `a verified route takes precedence over an uncertain route`() {
        val graph = DependencyGraph(
            listOf(node("f", DependencyType.BUSINESS_FUNCTION), node("v", DependencyType.PROVIDER)),
            listOf(edge("f", "v"), edge("f", "v", false)),
            now,
            GraphCoverage.UNKNOWN,
        )
        assertEquals(setOf("f"), graph.affectedBy("v").affectedFunctions)
        assertEquals(emptySet<String>(), graph.affectedBy("v").uncertainFunctions)
    }

    @Test
    fun `rejects invalid intervals and duplicate identities`() {
        assertThrows(IllegalArgumentException::class.java) { edge("a", "b", until = now.minusSeconds(1)) }
        val node = node("v", DependencyType.PROVIDER)
        assertThrows(IllegalArgumentException::class.java) {
            DependencyGraph(listOf(node, node), emptyList(), now, GraphCoverage.UNKNOWN)
        }
    }
}

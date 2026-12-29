// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain.bia

import java.time.Instant

/** A dependency is effective over a half-open interval and carries its source revision. */
data class Dependency(
    val fromId: String,
    val toId: String,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val sourceReference: String,
    val verified: Boolean,
) {
    init {
        require(fromId.isNotBlank() && toId.isNotBlank())
        require(sourceReference.isNotBlank())
        require(effectiveUntil == null || effectiveUntil > effectiveFrom)
    }

    fun isEffectiveAt(at: Instant): Boolean = effectiveFrom <= at && (effectiveUntil == null || at < effectiveUntil)
}

data class DependencyNode(val id: String, val type: DependencyType, val label: String) {
    init {
        require(id.isNotBlank() && label.isNotBlank())
    }
}

enum class DependencyType {
    BUSINESS_FUNCTION,
    PROCESS,
    PEOPLE,
    SITE,
    DATA,
    APPLICATION,
    SERVICE,
    ARRANGEMENT,
    PROVIDER,
}

enum class GraphCoverage { COMPLETE, INCOMPLETE, UNKNOWN }

data class DependencyImpact(
    val affectedFunctions: Set<String>,
    val uncertainFunctions: Set<String>,
    val unresolvedNodeIds: Set<String>,
    val coverage: GraphCoverage,
)

/**
 * A snapshot of approved and unverified dependency claims. Edges point from the consumer
 * to its dependency. The reverse traversal is cycle-safe and reports uncertainty rather
 * than treating incomplete source data as proof that a function is unaffected.
 */
class DependencyGraph(
    nodes: Collection<DependencyNode>,
    edges: Collection<Dependency>,
    asOf: Instant,
    private val coverage: GraphCoverage,
) {
    private val nodesById: Map<String, DependencyNode>
    private val incoming: Map<String, List<Dependency>>

    init {
        require(nodes.map { it.id }.distinct().size == nodes.size) { "Duplicate dependency node ID" }
        nodesById = nodes.associateBy { it.id }
        incoming = edges.filter { it.isEffectiveAt(asOf) }.groupBy { it.toId }
    }

    fun affectedBy(dependencyId: String): DependencyImpact {
        require(dependencyId.isNotBlank())
        val known = mutableSetOf<String>()
        val uncertain = mutableSetOf<String>()
        val unresolved = mutableSetOf<String>()
        val visited = mutableSetOf<Pair<String, Boolean>>()
        val pending = ArrayDeque<Pair<String, Boolean>>()
        pending.add(dependencyId to false)
        while (pending.isNotEmpty()) {
            val (id, uncertainPath) = pending.removeFirst()
            if (!visited.add(id to uncertainPath)) continue
            val node = nodesById[id]
            if (node == null) {
                unresolved.add(id)
            } else if (node.type == DependencyType.BUSINESS_FUNCTION) {
                if (uncertainPath) uncertain.add(id) else known.add(id)
            }
            for (edge in incoming[id].orEmpty()) {
                pending.add(edge.fromId to (uncertainPath || !edge.verified || node == null))
            }
        }
        return DependencyImpact(
            known,
            uncertain - known,
            unresolved,
            if (unresolved.isEmpty()) coverage else GraphCoverage.INCOMPLETE,
        )
    }
}

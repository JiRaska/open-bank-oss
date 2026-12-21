// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.domain

import com.openbank.libs.governed.GovernedPayload

/** Closed fact vocabulary; no arbitrary expressions or dynamically loaded operators. */
enum class ScopeDimension {
    INSTITUTION_TYPE,
    LICENSE_TYPE,
    SUPERVISOR,
    ESTABLISHMENT_JURISDICTION,
    ACTIVITY,
    ARRANGEMENT_KIND,
    MATERIALITY,
}

enum class ProfileKind { SUPRANATIONAL, NATIONAL, SUBNATIONAL, VOLUNTARY }

enum class ObligationNature { LAW, SUPERVISORY_GUIDANCE, VOLUNTARY_POLICY }

data class SourceRevision(val id: String, val authorityId: String, val revision: String, val locator: String) {
    init {
        require(listOf(id, authorityId, revision, locator).none(String::isBlank))
    }

    fun canonicalValue(): Map<String, String> = mapOf(
        "id" to id,
        "authorityId" to authorityId,
        "revision" to revision,
        "locator" to locator,
    )
}

data class ScopePredicate(val dimension: ScopeDimension, val allowedValues: Set<String>) {
    init {
        require(allowedValues.isNotEmpty() && allowedValues.none(String::isBlank))
    }

    fun canonicalValue(): Map<String, Any> = mapOf(
        "dimension" to dimension.name,
        "allowedValues" to allowedValues.sorted(),
    )
}

data class RegimeRequirement(
    val id: String,
    val nature: ObligationNature,
    val sourceRevisionIds: Set<String>,
    val controlRefs: Set<String>,
    val conflictsWith: Set<String> = emptySet(),
) {
    init {
        require(id.isNotBlank())
        require(sourceRevisionIds.isNotEmpty() && sourceRevisionIds.none(String::isBlank))
        require(controlRefs.isNotEmpty() && controlRefs.none(String::isBlank))
        require(conflictsWith.none { it.isBlank() || it == id || '.' !in it })
    }

    fun canonicalValue(): Map<String, Any> = mapOf(
        "id" to id,
        "nature" to nature.name,
        "sourceRevisionIds" to sourceRevisionIds.sorted(),
        "controlRefs" to controlRefs.sorted(),
        "conflictsWith" to conflictsWith.sorted(),
    )
}

data class RegimePack(
    val regimeId: String,
    val authorityId: String,
    val profileKind: ProfileKind,
    val scope: List<ScopePredicate>,
    val sources: List<SourceRevision>,
    val requirements: List<RegimeRequirement>,
) : GovernedPayload {
    init {
        require(regimeId.isNotBlank() && authorityId.isNotBlank())
        require(scope.isNotEmpty() && scope.map { it.dimension }.distinct().size == scope.size)
        require(sources.isNotEmpty() && sources.map { it.id }.distinct().size == sources.size)
        require(requirements.isNotEmpty() && requirements.map { it.id }.distinct().size == requirements.size)
        val sourceIds = sources.map { it.id }.toSet()
        require(requirements.all { it.id.startsWith("$regimeId.") && sourceIds.containsAll(it.sourceRevisionIds) })
        require(requirements.none { requirement -> requirement.conflictsWith.any { it.startsWith("$regimeId.") } })
    }

    override fun canonicalValue(): Map<String, Any> = mapOf(
        "regimeId" to regimeId,
        "authorityId" to authorityId,
        "profileKind" to profileKind.name,
        "scope" to scope.sortedBy { it.dimension.name }.map(ScopePredicate::canonicalValue),
        "sources" to sources.sortedBy { it.id }.map(SourceRevision::canonicalValue),
        "requirements" to requirements.sortedBy { it.id }.map(RegimeRequirement::canonicalValue),
    )

    companion object {
        const val ARTIFACT_TYPE = "operational-resilience-regime"
        const val SCHEMA_REF = "urn:openbank:schema:operational-resilience-regime:1"
    }
}

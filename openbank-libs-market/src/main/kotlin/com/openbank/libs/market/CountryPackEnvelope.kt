// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.market

import java.time.Instant
import java.time.LocalDate

/** ADR-0380 D3 country-pack metadata; wrapped by the ADR-0394 D7 governed envelope. Missing review, ownership or evidence is never a valid pack. */
data class CountryPackEnvelope(
    val schemaVersion: String,
    /** Governed artefact version (ADR-0394 D7 envelope `version`), >= 1. */
    val version: Int,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val sources: List<CountryPackSource>,
    val owners: List<CountryPackOwner>,
    val requiredControls: List<String>,
    val compatibility: CountryPackCompatibility,
    val evidence: List<CountryPackEvidence>,
) {
    init {
        require(schemaVersion.isNotBlank()) { "schemaVersion is required" }
        require(effectiveUntil == null || effectiveUntil.isAfter(effectiveFrom)) {
            "effectiveUntil must follow effectiveFrom"
        }
        require(version >= 1) { "version must be >= 1" }
        require(sources.isNotEmpty() && sources.distinct().size == sources.size) {
            "at least one distinct reviewed source is required"
        }
        require(owners.isNotEmpty() && owners.distinct().size == owners.size) {
            "at least one distinct accountable owner is required"
        }
        require(
            requiredControls.isNotEmpty() &&
                requiredControls.all { it.isNotBlank() } &&
                requiredControls.distinct().size == requiredControls.size,
        ) {
            "at least one distinct named control is required"
        }
        require(evidence.isNotEmpty() && evidence.distinct().size == evidence.size) {
            "at least one distinct evidence requirement is required"
        }
    }
}

data class CountryPackSource(
    val reference: String,
    val reviewedOn: LocalDate,
    val applicableFrom: LocalDate,
    val applicableUntil: LocalDate?,
) {
    init {
        require(reference.isNotBlank()) { "source reference is required" }
        require(applicableUntil == null || applicableUntil.isAfter(applicableFrom)) {
            "source applicableUntil must follow applicableFrom"
        }
    }
}

data class CountryPackOwner(val ownerId: String, val role: String) {
    init {
        require(ownerId.isNotBlank() && role.isNotBlank()) { "accountable owner and role are required" }
    }
}

data class CountryPackCompatibility(val minSchemaVersion: String, val maxSchemaVersion: String) {
    init {
        require(minSchemaVersion.isNotBlank() && maxSchemaVersion.isNotBlank()) {
            "compatibility schema range is required"
        }
    }
}

data class CountryPackEvidence(val requirement: String, val evidenceRef: String) {
    init {
        require(requirement.isNotBlank() && evidenceRef.isNotBlank()) {
            "evidence requirement and reference are required"
        }
    }
}

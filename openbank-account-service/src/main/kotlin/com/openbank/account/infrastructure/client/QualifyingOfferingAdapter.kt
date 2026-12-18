// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.client

import com.openbank.account.application.port.out.QualifyingOffering
import com.openbank.account.application.port.out.QualifyingOfferingPort
import com.openbank.account.application.port.out.QualifyingOfferings
import com.openbank.libs.domain.money.CurrencyCode
import io.quarkus.logging.Log
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.UUID

/**
 * Adapter over `GET /api/v2/qualifying-offerings` (ADR-0405 D6).
 *
 * It does not trust the endpoint's filter: an entry whose revision is not PUBLISHED, whose market
 * does not include [country], whose `capability` attribute differs, which carries no currency, or
 * which does not say `features.overdraft: false` (credit is forbidden here, ADR-0405 D4) is a
 * malformed answer, so the whole read is [QualifyingOfferings.Unavailable] — never a silently
 * shortened list, which could turn "two qualify" into "exactly one qualifies".
 */
@ApplicationScoped
class QualifyingOfferingAdapter(private val reads: ResilientProductCatalogReads) : QualifyingOfferingPort {

    // TooGenericExceptionCaught: same reasoning as ProductCatalogAdapter.findById.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun qualifying(capability: String, country: String, effectiveAt: Instant): QualifyingOfferings =
        try {
            when (val read = reads.qualifyingOfferings(capability, country, effectiveAt)) {
                is CatalogRead.Answered -> QualifyingOfferings.Answered(
                    read.body.map { it.toQualifying(capability, country) },
                )
                CatalogRead.NotFound -> {
                    Log.warnf("product-catalog has no qualifying-offerings route (404) for %s/%s", capability, country)
                    QualifyingOfferings.Unavailable
                }
                is CatalogRead.Refused -> {
                    Log.warnf("product-catalog refused qualifying offerings with HTTP %d", read.status)
                    QualifyingOfferings.Unavailable
                }
            }
        } catch (e: Exception) {
            Log.warnf(
                "product-catalog unavailable for qualifying offerings %s/%s: %s",
                capability,
                country,
                e.toString(),
            )
            QualifyingOfferings.Unavailable
        }

    private fun CatalogQualifyingOfferingResponse.toQualifying(
        capability: String,
        country: String,
    ): QualifyingOffering {
        require(revision.state == PUBLISHED) { "qualifying revision ${revision.id} is ${revision.state}" }
        require(UUID.fromString(offeringId) == UUID.fromString(revision.offeringId)) { "revision of another offering" }
        require(country in revision.marketCountries.orEmpty()) { "offering $offeringCode is outside $country" }
        require(revision.content.attributes.capability == capability) { "offering $offeringCode lacks $capability" }
        val currency = requireNotNull(revision.content.attributes.currency) { "offering $offeringCode has no currency" }
        require(CurrencyCode.isCanonical(currency)) { "offering $offeringCode has an invalid currency" }
        val overdraft = revision.content.attributes.features.overdraft
        require(overdraft != null && overdraft.isBoolean && !overdraft.booleanValue()) {
            "offering $offeringCode does not exclude an overdraft"
        }
        require(offeringCode.isNotBlank()) { "offering code must not be blank" }
        return QualifyingOffering(offeringCode, currency, revision.toPublishedRevision())
    }

    private companion object {
        const val PUBLISHED = "PUBLISHED"
    }
}

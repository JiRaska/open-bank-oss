// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.security

import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.application.port.out.VerifiedCompanyDirectory
import com.openbank.factoring.infrastructure.rest.FactoringReadMandate
import com.openbank.factoring.infrastructure.rest.VerifiedSellerFacility
import io.quarkus.logging.Log
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional
import java.util.UUID

/** One bank-issued read grant: this person, for this company, on this facility, under this KYB case. */
internal data class FactoringReadGrant(
    val actor: UUID,
    val business: UUID,
    val facilityId: String,
    val evidenceId: UUID,
)

/**
 * Resolves the seller facility from grants the bank installs with the deployment, never from request
 * data or a staff-entered seller label. No grants are configured by default, so every read is refused.
 *
 * A grant alone is not enough: KYB must still attest the same company under the same case on every
 * read. A closed, merged or re-onboarded company therefore loses access without a configuration change.
 */
@ApplicationScoped
class ConfiguredFactoringReadMandate(
    @ConfigProperty(name = "openbank.factoring.customer-read-grants")
    configured: Optional<String>,
    private val companies: VerifiedCompanyDirectory,
    private val store: FactoringStore,
) : FactoringReadMandate {
    private val grants: List<FactoringReadGrant> = parseReadGrants(configured.orElse(""))

    override fun authorizedFacility(actor: UUID, business: UUID): VerifiedSellerFacility? {
        // Two grants for one pair are ambiguous. Refuse instead of choosing a portfolio.
        val grant = grants.singleOrNull { it.actor == actor && it.business == business } ?: return null
        val company = companies.resolve(business) ?: return null
        if (company.partyId != business || company.evidenceId != grant.evidenceId) return null
        val facility = store.facility(grant.facilityId) ?: return null
        return VerifiedSellerFacility(facility.id, facility.sellerId)
    }
}

private const val GRANT_FIELDS = 4

/** `actor:business:facility:kybCase`, comma separated. One malformed entry withdraws the whole list. */
internal fun parseReadGrants(raw: String): List<FactoringReadGrant> = try {
    raw.split(',').map(String::trim).filter(String::isNotEmpty).map { entry ->
        val fields = entry.split(':').map(String::trim)
        require(fields.size == GRANT_FIELDS && fields.none(String::isEmpty)) { "Expected $GRANT_FIELDS fields" }
        val (actor, business) = fields.take(2).map(UUID::fromString)
        val (facility, evidence) = fields.drop(2)
        FactoringReadGrant(actor, business, facility, UUID.fromString(evidence))
            .also { require(it.actor != it.business) { "A company cannot act for itself" } }
    }
} catch (_: IllegalArgumentException) {
    // The value identifies customers. Report the fault without its contents.
    Log.error("openbank.factoring.customer-read-grants is malformed; customer factoring reads stay closed")
    emptyList()
}

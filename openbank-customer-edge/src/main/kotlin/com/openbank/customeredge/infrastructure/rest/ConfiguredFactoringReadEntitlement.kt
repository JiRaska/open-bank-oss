// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge.infrastructure.rest

import io.quarkus.logging.Log
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.util.Optional
import java.util.UUID

/**
 * Product entitlement for one person and one company, installed by the bank with the deployment.
 * Empty by default. It grants no facility: factoring-service holds its own grant and checks KYB itself,
 * and the resource still re-reads the person's current mandate for the company.
 */
@ApplicationScoped
class ConfiguredFactoringReadEntitlement(
    @ConfigProperty(name = "openbank.edge.factoring-read-grants")
    configured: Optional<String>,
) : FactoringReadEntitlement {
    private val grants: Set<Pair<UUID, UUID>> = parse(configured.orElse(""))

    override fun permitsRead(actor: UUID, business: UUID): Boolean = (actor to business) in grants

    private fun parse(raw: String): Set<Pair<UUID, UUID>> = try {
        raw.split(',').map(String::trim).filter(String::isNotEmpty).map { entry ->
            val fields = entry.split(':').map(String::trim)
            require(fields.size == 2) { "Expected actor:business" }
            (UUID.fromString(fields[0]) to UUID.fromString(fields[1]))
                .also { (actor, business) -> require(actor != business) { "A company cannot act for itself" } }
        }.toSet()
    } catch (_: IllegalArgumentException) {
        // The value identifies customers. Report the fault without its contents.
        Log.error("openbank.edge.factoring-read-grants is malformed; factoring reads stay closed")
        emptySet()
    }
}

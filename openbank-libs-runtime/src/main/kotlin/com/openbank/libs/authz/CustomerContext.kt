// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.NotFoundException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.util.UUID

/**
 * Who a request acts for, decided from the VERIFIED caller plus the `X-Customer-Party-Id` header (#17843).
 *
 * The header's ABSENCE is not evidence that a caller is not acting for a customer. A resource that
 * writes `if (customerPartyId != null) checkOwnership()` fails open for any customer-acting caller
 * that forgets, or is made to drop, the header. Here that question is answered by the token: a caller
 * whose verified `azp` (the client the token was issued TO) is a customer-acting client reads only on
 * a customer's behalf, so without the header it is [CustomerScope.MissingCustomer] and every
 * [CustomerScope.requireOwnership] fails closed.
 *
 * `azp` alone decides, never `preferred_username` or the principal name: a token issued to a
 * customer-acting client is customer-acting whoever's username it carries, and a forged
 * `service-account-…` username on another client's token buys nothing.
 */
sealed interface CustomerScope {
    /** A customer-scoped call: the resource must belong to [partyId]. */
    data class Customer(val partyId: UUID) : CustomerScope

    /** A staff or machine caller with no customer header: reach is what its OPA grant already decides. */
    data object Unscoped : CustomerScope

    /** A customer-acting caller WITHOUT the header: nothing may be read or changed. */
    data object MissingCustomer : CustomerScope

    /**
     * Fail closed with 404 (the same answer a non-owner gets, so existence is not disclosed) when
     * this scope may not touch a resource owned by [ownerPartyId]. A `null` owner is "unknown" and
     * is refused for any customer-scoped call.
     */
    fun requireOwnership(ownerPartyId: UUID?) {
        if (!permits(ownerPartyId)) throw NotFoundException()
    }

    /** The non-throwing form of [requireOwnership]. */
    fun permits(ownerPartyId: UUID?): Boolean = when (this) {
        is Customer -> ownerPartyId != null && ownerPartyId == partyId
        Unscoped -> true
        MissingCustomer -> false
    }

    /** The customer party, or 404 when this is not a customer-scoped call (customer-only routes). */
    fun requireCustomer(): UUID = (this as? Customer)?.partyId ?: throw NotFoundException()

    /** The customer party when customer-scoped, else `null`; never call this to decide ownership. */
    val customerPartyIdOrNull: UUID? get() = (this as? Customer)?.partyId
}

/** The pure decision, independent of CDI so it can be tested and reused from filters. */
object CustomerContext {
    /** Contract with customer-edge `UpstreamClient.PARTY_HEADER`. */
    const val HEADER = "X-Customer-Party-Id"

    /** Config key holding the customer-acting client ids; the default below is the fleet's one list. */
    const val CLIENTS_CONFIG_KEY = "openbank.authz.customer-acting-clients"

    /** The ONE fleet list of clients that call upstream only on a customer's behalf. */
    const val DEFAULT_CUSTOMER_ACTING_CLIENTS = "openbank-edge"

    fun resolve(identity: SecurityIdentity?, headerPartyId: UUID?, customerActingClients: Set<String>): CustomerScope {
        if (headerPartyId != null) return CustomerScope.Customer(headerPartyId)
        return if (isCustomerActing(
                identity,
                customerActingClients,
            )
        ) {
            CustomerScope.MissingCustomer
        } else {
            CustomerScope.Unscoped
        }
    }

    /**
     * True when the verified token was issued to a customer-acting client. Reads `azp` only. An
     * unreadable claim on a JWT fails towards customer-acting (closed), never towards unscoped.
     */
    fun isCustomerActing(identity: SecurityIdentity?, customerActingClients: Set<String>): Boolean {
        val jwt = identity?.principal as? JsonWebToken ?: return false
        return runCatching { (jwt.getClaim<Any?>("azp") as? String)?.let { it in customerActingClients } ?: false }
            .getOrDefault(true)
    }

    internal fun parseClients(raw: String): Set<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/**
 * CDI entry point: `customerContext.scope(customerPartyIdHeader).requireOwnership(account.partyId)`.
 * The client list comes from [CustomerContext.CLIENTS_CONFIG_KEY], defaulting to the fleet list.
 */
@ApplicationScoped
class CustomerContextResolver @Inject constructor(
    private val identity: SecurityIdentity,
    @ConfigProperty(
        name = CustomerContext.CLIENTS_CONFIG_KEY,
        defaultValue = CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS,
    )
    rawClients: String,
) {
    // An empty list would make every caller Unscoped, i.e. the fail-open this class exists to remove.
    private val clients = CustomerContext.parseClients(rawClients).also {
        require(it.isNotEmpty()) { "${CustomerContext.CLIENTS_CONFIG_KEY} must name at least one client" }
    }

    fun scope(headerPartyId: UUID?): CustomerScope = CustomerContext.resolve(identity, headerPartyId, clients)
}

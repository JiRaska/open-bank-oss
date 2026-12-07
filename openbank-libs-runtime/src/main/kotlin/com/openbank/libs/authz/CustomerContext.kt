// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import io.quarkus.runtime.LaunchMode
import io.quarkus.runtime.Startup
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

    /**
     * Config key: whether a verified JWT with no `azp`, or an identity that is not a verified JWT at
     * all, counts as customer-acting. Default `true` (fail closed). Only a `%test` profile may set it `false`: `@TestSecurity` under
     * quarkus-test-security-oidc mints a JWT principal with no claims, which no real Keycloak token
     * resembles (Keycloak always issues `azp`).
     */
    const val ABSENT_AZP_CONFIG_KEY = "openbank.authz.customer-context.absent-azp-is-customer-acting"

    fun resolve(
        identity: SecurityIdentity?,
        headerPartyId: UUID?,
        customerActingClients: Set<String>,
        absentAzpIsCustomerActing: Boolean = true,
    ): CustomerScope {
        if (headerPartyId != null) return CustomerScope.Customer(headerPartyId)
        val acting = isCustomerActing(identity, customerActingClients, absentAzpIsCustomerActing)
        return if (acting) CustomerScope.MissingCustomer else CustomerScope.Unscoped
    }

    /**
     * True when the verified token was issued to a customer-acting client. Reads `azp` only. An
     * absent, blank or unreadable `azp` on a JWT fails towards customer-acting (closed). So does a
     * missing, anonymous or non-JWT identity: nothing verified shows the caller does NOT act for a
     * customer, and "production always runs OIDC" is an assumption, not a control. Only
     * [absentAzpIsCustomerActing] `= false` (which [CustomerContextResolver] permits in the test launch
     * mode alone, for OIDC-off profiles and `@TestSecurity`) makes such an identity Unscoped.
     */
    fun isCustomerActing(
        identity: SecurityIdentity?,
        customerActingClients: Set<String>,
        absentAzpIsCustomerActing: Boolean = true,
    ): Boolean {
        // Not a verified JWT (no identity, anonymous, OIDC off): fail closed unless the test-mode switch is off.
        if (identity == null || identity.isAnonymous) return absentAzpIsCustomerActing
        val jwt = identity.principal as? JsonWebToken ?: return absentAzpIsCustomerActing
        // A verified JWT that names no client cannot be shown NOT to act for a customer: fail closed.
        return runCatching {
            val azp = (jwt.getClaim<Any?>("azp") as? String)?.takeIf { it.isNotBlank() }
            if (azp == null) absentAzpIsCustomerActing else azp in customerActingClients
        }.getOrDefault(true)
    }

    internal fun parseClients(raw: String): Set<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}

/**
 * CDI entry point: `customerContext.scope(customerPartyIdHeader).requireOwnership(account.partyId)`.
 * The client list comes from [CustomerContext.CLIENTS_CONFIG_KEY], defaulting to the fleet list.
 * `@Startup` so an empty list fails the BOOT, not the first request (@ApplicationScoped is lazy).
 */
@Startup
@ApplicationScoped
class CustomerContextResolver @Inject constructor(
    private val identity: SecurityIdentity,
    @ConfigProperty(
        name = CustomerContext.CLIENTS_CONFIG_KEY,
        defaultValue = CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS,
    )
    rawClients: String,
    @ConfigProperty(name = CustomerContext.ABSENT_AZP_CONFIG_KEY, defaultValue = "true")
    private val absentAzpIsCustomerActing: Boolean,
) {
    // An empty list would make every caller Unscoped, i.e. the fail-open this class exists to remove.
    private val clients = CustomerContext.parseClients(rawClients).also {
        require(it.isNotEmpty()) { "${CustomerContext.CLIENTS_CONFIG_KEY} must name at least one client" }
    }

    init {
        // The claimless-JWT switch exists for @TestSecurity only; anywhere else it is a fail-open.
        require(absentAzpIsCustomerActing || LaunchMode.current() == LaunchMode.TEST) {
            "${CustomerContext.ABSENT_AZP_CONFIG_KEY}=false is allowed only in the test launch mode"
        }
    }

    fun scope(headerPartyId: UUID?): CustomerScope =
        CustomerContext.resolve(identity, headerPartyId, clients, absentAzpIsCustomerActing)
}

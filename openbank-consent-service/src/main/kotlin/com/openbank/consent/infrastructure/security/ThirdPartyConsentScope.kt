// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.infrastructure.security

import com.openbank.consent.application.port.`in`.GetConsentUseCase
import com.openbank.consent.application.usecase.ConsentNotFoundException
import com.openbank.consent.domain.model.ConsentScope
import com.openbank.consent.domain.model.GranteeType
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.ForbiddenException
import java.util.UUID

/**
 * Confines psd2-service to third-party consents (#15016).
 *
 * The policy can admit that identity to an action but sees only the grantee id a request names, never
 * the grantee TYPE of the stored consent. Without this, the service that faces third parties could
 * also touch marketing, credit and AI-agent consents. Every other caller is unaffected.
 */
@ApplicationScoped
class ThirdPartyConsentScope(private val identity: SecurityIdentity, private val consents: GetConsentUseCase) {

    /** Whether the caller is psd2-service, by its verified machine identity. */
    fun applies(): Boolean = ServiceAccountIdentity.isPrincipal(identity, PSD2_PRINCIPAL)

    fun requireGrantable(granteeType: GranteeType, scopes: Set<ConsentScope>) {
        if (!applies()) return
        if (granteeType != GranteeType.TPP || scopes.isEmpty() || !THIRD_PARTY_SCOPES.containsAll(scopes)) {
            throw ForbiddenException("psd2-service may request third-party PSD2 consents only")
        }
    }

    /** The only grantee type the caller may learn about, or `null` when it is not confined. */
    fun visibleGranteeType(): GranteeType? = if (applies()) GranteeType.TPP else null

    /** Answers as if a consent of another kind did not exist, so its presence is not disclosed. */
    suspend fun requireVisible(consentId: UUID) {
        if (applies() && consents.getConsent(consentId).granteeType != GranteeType.TPP) {
            throw ConsentNotFoundException(consentId)
        }
    }

    /** For questions keyed by party rather than by consent, which psd2-service has no reason to ask. */
    fun requireOtherCaller() {
        if (applies()) throw ForbiddenException("psd2-service may ask about one consent at a time only")
    }

    companion object {
        const val PSD2_PRINCIPAL = "service-account-openbank-psd2"

        val THIRD_PARTY_SCOPES = setOf(
            ConsentScope.ACCOUNTS_READ,
            ConsentScope.BALANCES_READ,
            ConsentScope.TRANSACTIONS_READ,
            ConsentScope.STATEMENTS_READ,
            ConsentScope.PAYMENT_ACCOUNTS_READ,
            ConsentScope.STANDING_ORDERS_READ,
            ConsentScope.DIRECT_DEBITS_READ,
            ConsentScope.PAYMENTS_INITIATE,
            ConsentScope.PAYMENTS_STATUS_READ,
            ConsentScope.DOMESTIC_PAYMENT_INITIATE,
            ConsentScope.SIPO_PAYMENT_INITIATE,
            ConsentScope.FUNDS_CONFIRMATION,
        )
    }
}

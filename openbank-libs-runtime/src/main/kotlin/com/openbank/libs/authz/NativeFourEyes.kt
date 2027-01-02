// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import java.lang.reflect.Method

/** Only a typed proposal + independent disposition may supply its own ceremony for account freeze. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class IndependentLifecycleReview

/**
 * ADR-0223 D4, #20857. This is a minimum obligation, never an authorization grant. The
 * service still needs a positive PDP decision before it may issue or consume an approval.
 * Match exact commands, not verbs: unrelated service workflows keep their own rollout.
 */
internal object NativeFourEyes {
    val actions = setOf(
        "account.freeze",
        "balance.credit",
        "balance.debit",
        "billing.post",
        "billing.reverse",
        "clearingBatch.settle",
        "consent.grant",
        "consent.revoke",
        "domestic-payment.transitionStatus",
        "fx.convert",
        "ledger.reverse",
        "lending.disburse",
        "lending.collateralRegister",
        "sctInstPayment.recall",
        "sepaPayment.transitionStatus",
        "swift.send",
        "transaction.reverse",
    )

    // Keep existing automation running only on its own action, token identity AND
    // policy grant. A generic role, principal display name or bare "allow" is insufficient.
    // The local OPA extension still owns resource and grantee restrictions.
    private fun machineGrants(action: String): Map<String, String> = when (action) {
        "consent.grant" -> mapOf(
            "openbank-edge" to "service-consent-m2m-credit",
            "openbank-psd2" to "service-consent-psd2",
            "openbank-services" to "service-consent-m2m-marketing",
        )
        "consent.revoke" -> mapOf(
            "openbank-edge" to "edge-service-consent",
            "openbank-psd2" to "service-consent-psd2",
            "openbank-services" to "service-consent-m2m-marketing",
        )
        "transaction.reverse" -> mapOf(
            "openbank-sepa-payment" to "service-sepa-payment-transaction-write",
        )
        "balance.credit", "balance.debit" -> mapOf(
            "openbank-services" to "service-balance-m2m",
            "openbank-settlement" to "service-settlement-balance-move",
        )
        "ledger.reverse" -> mapOf(
            "openbank-services" to "service-ledger-reverse",
            "openbank-transaction" to "service-transaction-ledger-write",
        )
        else -> emptyMap()
    }

    fun enforced(action: String, rollout: Boolean, native: Boolean): Boolean = rollout || (native && action in actions)

    fun requiresReview(
        query: AuthzQuery,
        decision: AuthzDecision,
        identity: SecurityIdentity,
        method: Method,
        native: Boolean,
    ): Boolean {
        if (!native || query.action !in actions) return decision.attributes["four_eyes_required"] == true
        // The typed proposal and disposition enforce their own maker/checker binding.
        if (query.action == "account.freeze" && method.isAnnotationPresent(IndependentLifecycleReview::class.java)) {
            return false
        }
        val client = query.principal.clientId
        if (client != null) {
            val grant = machineGrants(query.action)[client]
            val allowed = query.principal.serviceAccount &&
                grant != null &&
                grant == decision.reason &&
                query.principal.id == "service-account-$client" &&
                decision.allow
            if (!allowed) throw PolicyDeniedException("verified automation grant required")
            return false
        }
        requireVerifiedStaff(query, identity)
        return true
    }

    private fun requireVerifiedStaff(query: AuthzQuery, identity: SecurityIdentity) {
        val subject = identity.principal as? JsonWebToken ?: throw PolicyDeniedException("staff token required")
        val staff = StaffIdentities.from(subject)
        val human = query.principal.type == "HUMAN" &&
            "ROLE_CUSTOMER" !in query.principal.roles &&
            staff.account == query.principal.id &&
            ServiceAccountIdentity.isInteractiveHumanToken(subject)
        if (!human || !staff.strongAuth || staff.person.isNullOrBlank()) {
            throw PolicyDeniedException("verified staff identity and strong authentication required")
        }
    }

    fun matchesVerifiedMaker(approval: PendingApproval?, identity: SecurityIdentity): Boolean {
        if (approval == null) return false
        if (approval.action !in actions) return true
        return approval.makerActorKind == MakerActorKind.HUMAN &&
            !approval.makerPersonId.isNullOrBlank() &&
            approval.makerPersonId == StaffIdentities.personOf(identity)
    }
}

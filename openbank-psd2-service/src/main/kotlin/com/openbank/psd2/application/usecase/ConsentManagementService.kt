// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.AuthorisationQuery
import com.openbank.psd2.application.port.`in`.ConsentAuthorisation
import com.openbank.psd2.application.port.`in`.ConsentManagementUseCase
import com.openbank.psd2.application.port.`in`.CreateConsentCommand
import com.openbank.psd2.application.port.`in`.DeleteConsentCommand
import com.openbank.psd2.application.port.`in`.GetConsentQuery
import com.openbank.psd2.application.port.`in`.ScaStatusOb
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.ConsentAuthorisationStore
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.NewConsent
import com.openbank.psd2.application.port.out.PsuApprovalClient
import com.openbank.psd2.application.port.out.PsuDecision
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.ConsentStatusOb
import com.openbank.psd2.domain.model.ObAccess
import com.openbank.psd2.domain.model.ObAccountRef
import com.openbank.psd2.domain.model.ObConsentResponse
import com.openbank.psd2.domain.model.ObLinks
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

class AuthorisationNotFoundException : RuntimeException("The authorisation does not exist for this consent")
class ConsentNotPendingException : RuntimeException("The consent is not awaiting an authorisation")

/**
 * The life of an account-information consent, on consent-service and sca-service (#15016).
 *
 * The third party names accounts; the bank decides whose they are. The PSU approves on their own
 * device, and a consent becomes valid only when the challenge signed for THAT consent was approved.
 */
@ApplicationScoped
class ConsentManagementService(
    private val consentClient: ConsentServiceClient,
    private val accountClient: AccountServiceClient,
    private val approvals: PsuApprovalClient,
    private val authorisations: ConsentAuthorisationStore,
    private val clock: Clock,
) : ConsentManagementUseCase {

    override suspend fun createConsent(command: CreateConsentCommand): ObConsentResponse {
        val request = command.request
        val today = LocalDate.now(clock)
        requireNoNullAccountRefs(request.access)
        val ibans = requestedIbans(request.access)
        if (request.validUntil.isBefore(today)) throw Psd2RequestFormatException("validUntil is in the past")
        // The last day counts in full, so this many days ahead stays within consent-service's 90 x 24 hours.
        val validUntil = minOf(request.validUntil, today.plusDays(MAX_DAYS_AHEAD))
        val partyId = ownerOf(ibans)

        val consentId = consentClient.createConsent(
            NewConsent(
                partyId = partyId,
                granteeId = command.tppId,
                granteeName = command.tppName,
                scopes = buildScopes(request.access),
                accountIbans = ibans,
                validUntil = validUntil,
                redirectUri = command.redirectUri,
                requestId = command.requestId,
            ),
        )
        val challengeId = requestApproval(partyId, consentId)

        return ObConsentResponse(
            consentId = consentId,
            consentStatus = ConsentStatusOb.RECEIVED,
            access = request.access,
            recurringIndicator = request.recurringIndicator,
            validUntil = validUntil,
            frequencyPerDay = request.frequencyPerDay,
            lastActionDate = today,
            links = ObLinks(
                self = "/open-banking/v2/consents/$consentId",
                status = "/open-banking/v2/consents/$consentId/status",
                scaStatus = "/v1/consents/$consentId/authorisations/$challengeId",
            ),
        )
    }

    override suspend fun getConsent(query: GetConsentQuery): ObConsentResponse {
        val consent = settled(consentClient.requireOwn(query.consentId, query.tppId)).consent
        return ObConsentResponse(
            consentId = consent.consentId,
            consentStatus = statusOf(consent.status),
            access = accessOf(consent),
            recurringIndicator = true,
            validUntil = consent.validTo.toLocalDate(),
            frequencyPerDay = 4,
            // consent-service does not report it; absent rather than today's date.
            lastActionDate = null,
            links = ObLinks(self = "/open-banking/v2/consents/${consent.consentId}"),
        )
    }

    override suspend fun getConsentStatus(query: GetConsentQuery): ConsentStatusOb =
        statusOf(settled(consentClient.requireOwn(query.consentId, query.tppId)).consent.status)

    /** A consent that is already over stays as it ended; deleting it again changes nothing. */
    override suspend fun deleteConsent(command: DeleteConsentCommand) {
        val consent = consentClient.requireOwn(command.consentId, command.tppId)
        when (consent.status) {
            ACTIVE -> consentClient.revokeConsent(consent)
            PENDING_SCA -> consentClient.rejectConsent(consent.consentId, "Withdrawn by the third party")
        }
    }

    override suspend fun startAuthorisation(query: GetConsentQuery): ConsentAuthorisation {
        // Settled first: an approval given to an earlier challenge must not be asked for twice.
        val consent = settled(consentClient.requireOwn(query.consentId, query.tppId)).consent
        if (consent.status != PENDING_SCA) throw ConsentNotPendingException()
        return ConsentAuthorisation(requestApproval(consent.partyId, consent.consentId), ScaStatusOb.STARTED)
    }

    override suspend fun getAuthorisation(query: AuthorisationQuery): ConsentAuthorisation {
        val consent = consentClient.requireOwn(query.consentId, query.tppId)
        val known = authorisations.of(consent.consentId).map(UUID::toString)
        if (query.authorisationId !in known) throw AuthorisationNotFoundException()
        val id = UUID.fromString(query.authorisationId)
        val now = settled(consent)
        val status = when (now.consent.status) {
            PENDING_SCA -> now.decisions[id]?.scaStatus ?: ScaStatusOb.FAILED
            REJECTED -> ScaStatusOb.FAILED
            else -> ScaStatusOb.FINALISED
        }
        return ConsentAuthorisation(id, status)
    }

    private suspend fun requestApproval(partyId: String, consentId: String): UUID =
        approvals.requestConsentApproval(partyId, consentId).also { authorisations.add(consentId, it) }

    private class Settled(val consent: ConsentSnapshot, val decisions: Map<UUID, PsuDecision> = emptyMap())

    /**
     * Carries the PSU's decision over to consent-service, and reports the consent as it then is.
     * consent-service re-checks that the challenge was completed for this very consent, so an answer
     * that proves nothing by itself ([PsuDecision.NOT_SPENDABLE]) may be put to it safely: that is how a
     * crash between spending the challenge and activating the consent heals.
     */
    private suspend fun settled(consent: ConsentSnapshot): Settled {
        if (consent.status != PENDING_SCA) return Settled(consent)
        val decisions = linkedMapOf<UUID, PsuDecision>()
        for (challengeId in authorisations.of(consent.consentId)) {
            val decision = approvals.spendConsentApproval(challengeId, consent.partyId, consent.consentId)
            decisions[challengeId] = decision
            when (decision) {
                PsuDecision.APPROVED, PsuDecision.NOT_SPENDABLE ->
                    consentClient.activateConsent(consent.consentId, challengeId)
                PsuDecision.REFUSED -> consentClient.rejectConsent(consent.consentId, "Refused by the customer")
                PsuDecision.PENDING, PsuDecision.EXPIRED -> continue
            }
            val after = consentClient.getConsent(consent.consentId) ?: throw ConsentNotFoundException(consent.consentId)
            if (after.status != PENDING_SCA) return Settled(after, decisions)
        }
        return Settled(consent, decisions)
    }

    /** One owner for all of them, or nothing: whose account it is stays unsaid. */
    private suspend fun ownerOf(ibans: List<String>): String {
        val owners = ibans.map { accountClient.findByIban(it)?.takeIf { account -> account.open }?.partyId }.toSet()
        return owners.singleOrNull() ?: throw Psd2RequestFormatException("The accounts cannot be used together")
    }

    /**
     * consent-service grants every scope on every listed account, so a request for different accounts per
     * kind of data would be granted wider than it was asked. Such a request is refused, and so is one
     * that names no account: there is no page on which the PSU could pick one.
     */
    private fun requestedIbans(access: ObAccess): List<String> {
        val lists = with(access) {
            listOfNotNull(
                accounts,
                balances,
                transactions,
                additionalInformation?.standingOrders,
                additionalInformation?.directDebits,
            )
        }.map { refs ->
            refs.map { it?.iban ?: throw Psd2RequestFormatException("Every account must be named by its IBAN") }.toSet()
        }.toSet()
        val ibans = lists.singleOrNull()
            ?: throw Psd2RequestFormatException("Every kind of access must name the same accounts")
        if (ibans.isEmpty()) throw Psd2RequestFormatException("At least one account must be named")
        return ibans.toList()
    }

    private fun accessOf(consent: ConsentSnapshot): ObAccess {
        val refs = consent.accountIbans.map { ObAccountRef(it, null, null, null, null, null) }
        return ObAccess(
            accounts = refs.takeIf { "ACCOUNTS_READ" in consent.scopes },
            balances = refs.takeIf { "BALANCES_READ" in consent.scopes },
            transactions = refs.takeIf { "TRANSACTIONS_READ" in consent.scopes },
            additionalInformation = null,
        )
    }

    private fun buildScopes(access: ObAccess): Set<String> = buildSet {
        if (access.accounts != null) add("ACCOUNTS_READ")
        if (access.balances != null) add("BALANCES_READ")
        if (access.transactions != null) add("TRANSACTIONS_READ")
        access.additionalInformation?.standingOrders?.let { add("STANDING_ORDERS_READ") }
        access.additionalInformation?.directDebits?.let { add("DIRECT_DEBITS_READ") }
    }

    /**
     * Reject a `null` JSON array element with a 400 (#7867). Jackson null-checks constructor
     * parameters but not collection elements, so `[null]` deserialises into a list holding a
     * null; without this guard the first dereference was an NPE that `GenericExceptionMapper`
     * rendered as a 500. `IllegalArgumentException` maps to 400 via libs-runtime.
     */
    private fun requireNoNullAccountRefs(access: ObAccess) {
        mapOf(
            "accounts" to access.accounts,
            "balances" to access.balances,
            "transactions" to access.transactions,
        ).forEach { (field, refs) ->
            refs?.forEachIndexed { index, ref ->
                requireNotNull(ref) { "access.$field[$index] must not be null" }
            }
        }
    }

    private fun statusOf(status: String): ConsentStatusOb = when (status) {
        ACTIVE -> ConsentStatusOb.VALID
        PENDING_SCA -> ConsentStatusOb.RECEIVED
        "REVOKED" -> ConsentStatusOb.REVOKED_BY_PSU
        "EXPIRED" -> ConsentStatusOb.EXPIRED
        REJECTED -> ConsentStatusOb.REJECTED
        "SUPERSEDED" -> ConsentStatusOb.TERMINATED_BY_ASPSP
        // A state this facade does not know must not be shown to the TPP as one it does.
        else -> throw UpstreamUnavailableException("consent-service")
    }

    private companion object {
        const val ACTIVE = "ACTIVE"
        const val PENDING_SCA = "PENDING_SCA"
        const val REJECTED = "REJECTED"
        const val MAX_DAYS_AHEAD = 89L
    }
}

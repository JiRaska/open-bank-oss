// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.BusinessSigningRepository
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.GrantValidityRepository
import com.openbank.delegation.application.port.out.McpSpendingMandateConflictException
import com.openbank.delegation.application.port.out.McpSpendingMandateRepository
import com.openbank.delegation.application.port.out.ScaChallengeClient
import com.openbank.delegation.domain.event.McpGrantValidityShortened
import com.openbank.delegation.domain.event.McpSpendingMandateChanged
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.MANDATE_SCA_REFERENCE_PREFIX
import com.openbank.delegation.domain.model.MandatePayeePolicy
import com.openbank.delegation.domain.model.MandateWideningRequiresScaException
import com.openbank.delegation.domain.model.McpMandateErrorCode
import com.openbank.delegation.domain.model.McpSpendingMandate
import com.openbank.delegation.domain.model.canonicalSha256
import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** The customer-supplied shape of a mandate; ids and revision are the server's. */
data class McpSpendingMandateSpec(
    val currency: String,
    val maxPerPayment: java.math.BigDecimal?,
    val maxPerPeriod: java.math.BigDecimal?,
    val period: Duration?,
    val payeePolicy: MandatePayeePolicy,
    val listedPayeeIbans: Set<String>,
    val expiresAt: OffsetDateTime?,
)

/** No ACTIVE propose-capable MCP grant of this party has this id (indistinguishable from absent). */
class McpMandateGrantNotFoundException :
    NotFound(
        clientMessage = "MCP grant not found",
        errorCode = McpMandateErrorCode.MCP_MANDATE_GRANT_NOT_FOUND,
    )

/**
 * ADR-0400 D4 — customer CRUD of a grant's spending mandate. A provable narrowing of an EXISTING
 * mandate needs only the customer's session; creating the first mandate, any other change and every
 * removal need an SCA challenge this service CONSUMES, whose reference links it to the canonical
 * hash of exactly the new mandate.
 */
@ApplicationScoped
class McpSpendingMandateService(
    private val grants: DelegationRepository,
    private val mandates: McpSpendingMandateRepository,
    private val sca: ScaChallengeClient,
    private val trustedPayees: BusinessSigningRepository,
    private val clock: Clock,
) {
    @Inject
    lateinit var validity: GrantValidityRepository

    @Inject
    constructor(
        grants: DelegationRepository,
        mandates: McpSpendingMandateRepository,
        sca: ScaChallengeClient,
        trustedPayees: BusinessSigningRepository,
    ) : this(grants, mandates, sca, trustedPayees, Clock.systemUTC())

    suspend fun get(partyId: UUID, grantId: UUID): McpSpendingMandate? {
        ownedGrant(partyId, grantId)
        return mandates.find(grantId)
    }

    suspend fun put(
        partyId: UUID,
        grantId: UUID,
        spec: McpSpendingMandateSpec,
        scaChallengeId: UUID?,
    ): McpSpendingMandate {
        val grant = ownedGrant(partyId, grantId)
        require(spec.expiresAt == null || grant.validTo == null || !spec.expiresAt.isAfter(grant.validTo)) {
            "a mandate cannot outlive its grant"
        }
        val current = mandates.find(grantId)
        val next = McpSpendingMandate(
            id = current?.id ?: Ids.newId(),
            grantId = grantId,
            currency = spec.currency,
            maxPerPayment = spec.maxPerPayment,
            maxPerPeriod = spec.maxPerPeriod,
            period = spec.period,
            payeePolicy = spec.payeePolicy,
            listedPayeeIbans = spec.listedPayeeIbans,
            expiresAt = spec.expiresAt,
            revision = current?.revision ?: 0,
        )
        // ADR-0400 D4: the FIRST mandate on a grant always needs SCA. "No mandate" means different
        // things under the two states of the required flag (unrestricted vs refused), so no single
        // narrowing argument holds for both. The app creates it inside the connect ceremony, bound
        // to that ceremony's challenge, so the customer sees no extra prompt.
        val widened = current == null || current.requiresScaToBecome(next, trustedFor(partyId, current, next))
        if (widened) consumeSca(partyId, scaChallengeId, MANDATE_SCA_REFERENCE_PREFIX + next.canonicalSha256())
        return requireNotNull(
            mandates.write(current?.revision, grantId, next) { stored -> event(grant, stored, widened) },
        )
    }

    /**
     * ADR-0400 D5 — end one account's MCP scope earlier. A narrowing, so the customer session is
     * enough. The grant row change fires the V54 trigger, which clamps the mandate expiry and
     * publishes its own event; this publishes the grant-side event in the same transaction.
     */
    suspend fun shortenValidity(partyId: UUID, grantId: UUID, validTo: OffsetDateTime): DelegationGrant {
        val grant = ownedGrant(partyId, grantId)
        val now = OffsetDateTime.now(clock)
        val shortened = grant.shortenValidity(validTo, now)
        val written = validity.shortenValidity(
            shortened,
            grant.validTo,
            McpGrantValidityShortened(
                aggregateId = grant.id,
                partyId = grant.grantorPartyId,
                mcpClientId = requireNotNull(grant.granteeClientId),
                previousValidTo = grant.validTo,
                validTo = validTo,
                occurredAt = now.toInstant(),
            ),
        )
        if (!written) throw McpSpendingMandateConflictException()
        return shortened
    }

    /** Removing a mandate is the widest change there is: always SCA. */
    suspend fun delete(partyId: UUID, grantId: UUID, scaChallengeId: UUID?) {
        val grant = ownedGrant(partyId, grantId)
        val current = mandates.find(grantId) ?: return
        consumeSca(partyId, scaChallengeId, "${MANDATE_SCA_REFERENCE_PREFIX}remove:$grantId")
        mandates.write(current.revision, grantId, null) { event(grant, null, widened = true) }
    }

    /**
     * The party's ACTIVE trusted payees, read only for KNOWN -> LISTED (the one transition that
     * needs them). A failed read returns null, which the domain rule turns into "SCA required".
     */
    @Suppress("TooGenericExceptionCaught") // any lookup failure must fail SAFE (require SCA), never open
    private suspend fun trustedFor(partyId: UUID, current: McpSpendingMandate, next: McpSpendingMandate): Set<String>? {
        if (current.payeePolicy != MandatePayeePolicy.KNOWN_PAYEES ||
            next.payeePolicy != MandatePayeePolicy.LISTED_PAYEES
        ) {
            return null
        }
        return try {
            trustedPayees.listActivePayees(partyId).mapTo(HashSet()) { it.iban }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            LOG.warnf("trusted-payee lookup failed; the mandate change will require SCA (%s)", e.javaClass.simpleName)
            null
        }
    }

    private suspend fun consumeSca(partyId: UUID, challengeId: UUID?, reference: String) {
        if (challengeId == null) throw MandateWideningRequiresScaException()
        sca.consumeChallenge(challengeId, partyId, reference)
    }

    private fun event(grant: DelegationGrant, stored: McpSpendingMandate?, widened: Boolean) =
        McpSpendingMandateChanged(
            aggregateId = grant.id,
            mandateId = stored?.id,
            partyId = grant.grantorPartyId,
            mcpClientId = requireNotNull(grant.granteeClientId),
            revision = stored?.revision ?: -1,
            payeePolicy = stored?.payeePolicy,
            removed = stored == null,
            widened = widened,
            scaConsumed = widened,
            occurredAt = clock.instant(),
        )

    private suspend fun ownedGrant(partyId: UUID, grantId: UUID): DelegationGrant {
        val now = OffsetDateTime.now(clock)
        return grants.findById(grantId)?.takeIf {
            it.grantorPartyId == partyId &&
                it.granteeType == DelegationGranteeType.MCP_CLIENT &&
                it.hasCapability(DelegationCapability.ACCOUNT_PROPOSE_PAYMENT) &&
                it.isActiveOn(now)
        } ?: throw McpMandateGrantNotFoundException()
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(McpSpendingMandateService::class.java)
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.openbank.delegation.domain.model.MandateCheckUnavailableException
import com.openbank.delegation.domain.model.MandatePayeePolicy
import com.openbank.delegation.domain.model.MandateRefusal
import com.openbank.delegation.domain.model.MandateRefusedException
import com.openbank.delegation.domain.model.McpSpendingMandate
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalPayload
import io.smallrye.mutiny.Uni
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0400 D2 — evaluates a proposal against its grant's spending mandate INSIDE the caller's
 * transaction, after the caller took the lock that serialises the grant. Every failure to read is a
 * failure of the transaction, never an admission.
 */
internal object McpMandateEnforcer {

    /**
     * Completes normally when admitted; fails with [MandateRefusedException] when refused. Called at
     * create (advisory precheck) and at approval (binding, under the grant row lock) with the SAME rule:
     * the full mandate, payee policy included, re-read from the store each time.
     */
    fun enforce(
        session: Mutiny.Session,
        proposal: PaymentProposal,
        mandateRequired: Boolean,
        now: OffsetDateTime,
    ): Uni<McpSpendingMandate?> = load(session, proposal.grantId).flatMap { mandate ->
        if (mandate == null) {
            return@flatMap if (mandateRequired) {
                refuse(MandateRefusal.MANDATE_REQUIRED)
            } else {
                Uni.createFrom().nullItem()
            }
        }
        committed(session, proposal, mandate, now).flatMap { committed ->
            grantValidTo(session, proposal.grantId).flatMap { grantValidTo ->
                knownPayees(session, proposal, mandate).flatMap { known ->
                    val payload = proposal.payload
                    val refusal = mandate.evaluate(
                        creditorIban = (payload as? PaymentProposalPayload)?.creditorIban,
                        amount = payload.amount,
                        amountCurrency = payload.currency,
                        committedInPeriod = committed,
                        knownPayeeIbans = { known },
                        now = now,
                        grantValidTo = grantValidTo,
                    )
                    if (refusal == null) Uni.createFrom().item(mandate) else refuse(refusal)
                }
            }
        }
    }

    private fun refuse(refusal: MandateRefusal): Uni<McpSpendingMandate?> =
        Uni.createFrom().failure(MandateRefusedException(refusal))

    fun load(session: Mutiny.Session, grantId: UUID): Uni<McpSpendingMandate?> =
        session.createNativeQuery<Array<Any?>>(FIND_SQL)
            .setParameter("grant", grantId)
            .resultList
            .flatMap { rows ->
                val row = rows.singleOrNull() ?: return@flatMap Uni.createFrom().nullItem<McpSpendingMandate>()
                val id = row[COL_ID] as UUID
                session.createNativeQuery<String>(PAYEES_SQL)
                    .setParameter("mandate", id)
                    .resultList
                    .map { payees -> toMandate(row, payees.toSet()) }
            }

    private fun toMandate(row: Array<Any?>, payees: Set<String>) = McpSpendingMandate(
        id = row[COL_ID] as UUID,
        grantId = row[COL_GRANT] as UUID,
        currency = row[COL_CURRENCY].toString().trim(),
        maxPerPayment = row[COL_PER_PAYMENT] as? BigDecimal,
        maxPerPeriod = row[COL_PER_PERIOD] as? BigDecimal,
        period = (row[COL_PERIOD] as? Number)?.let { Duration.ofSeconds(it.toLong()) },
        payeePolicy = MandatePayeePolicy.valueOf(row[COL_POLICY] as String),
        listedPayeeIbans = payees,
        expiresAt = toOffset(row[COL_EXPIRES]),
        revision = (row[COL_REVISION] as Number).toLong(),
    )

    // Column positions of FIND_SQL's select list.
    private const val COL_ID = 0
    private const val COL_GRANT = 1
    private const val COL_CURRENCY = 2
    private const val COL_PER_PAYMENT = 3
    private const val COL_PER_PERIOD = 4
    private const val COL_PERIOD = 5
    private const val COL_POLICY = 6
    private const val COL_EXPIRES = 7
    private const val COL_REVISION = 8

    /**
     * ADR-0400 D2 — ONE period total: APPROVED and EXECUTED proposals of the grant decided within
     * the rolling period ending [now]. Binding at approval (under the grant lock); the same number
     * is an advisory precheck at create (this + candidate amount). PENDING proposals never count.
     */
    private fun committed(
        session: Mutiny.Session,
        proposal: PaymentProposal,
        mandate: McpSpendingMandate,
        now: OffsetDateTime,
    ): Uni<BigDecimal> {
        val since = mandate.periodStart(now) ?: return Uni.createFrom().item(BigDecimal.ZERO)
        return session.createNativeQuery<BigDecimal>(PERIOD_TOTAL_SQL)
            .setParameter("grant", proposal.grantId)
            .setParameter("id", proposal.id)
            .setParameter("since", since)
            .setParameter("currency", mandate.currency)
            .singleResult
            .map { it ?: BigDecimal.ZERO }
    }

    private fun grantValidTo(session: Mutiny.Session, grantId: UUID): Uni<OffsetDateTime?> =
        session.createNativeQuery<Any>(GRANT_VALID_TO_SQL)
            .setParameter("grant", grantId)
            .resultList
            .map { rows -> rows.firstOrNull()?.let(::toOffset) }

    private fun knownPayees(
        session: Mutiny.Session,
        proposal: PaymentProposal,
        mandate: McpSpendingMandate,
    ): Uni<Set<String>> {
        if (mandate.payeePolicy != MandatePayeePolicy.KNOWN_PAYEES) return Uni.createFrom().item(emptySet())
        return session.createNativeQuery<String>(KNOWN_PAYEES_SQL)
            .setParameter("party", proposal.partyId)
            .resultList
            .map { it.toSet() }
            // Fail closed with a STABLE error: an unreadable trusted-payee set is neither "no payees"
            // (a refusal reason) nor "any payee" (an admission).
            .onFailure().transform(::MandateCheckUnavailableException)
    }

    private fun toOffset(value: Any?): OffsetDateTime? = when (value) {
        null -> null
        is OffsetDateTime -> value
        is java.time.Instant -> value.atOffset(ZoneOffset.UTC)
        is java.time.LocalDateTime -> value.atOffset(ZoneOffset.UTC)
        is java.sql.Timestamp -> value.toInstant().atOffset(ZoneOffset.UTC)
        else -> error("unexpected timestamp type ${value.javaClass}")
    }

    const val LOCK_GRANT_FOR_APPROVAL_SQL =
        "select cast(id as text) from delegation_grants where id = :grant for update"
    private const val FIND_SQL = """
        select id, grant_id, currency, max_per_payment, max_per_period, period_seconds, payee_policy,
               expires_at, revision
          from mcp_spending_mandates where grant_id = :grant
    """
    private const val PAYEES_SQL = "select iban from mcp_spending_mandate_payees where mandate_id = :mandate"
    private const val KNOWN_PAYEES_SQL =
        "select iban from trusted_payees where entity_party_id = :party and status = 'ACTIVE'"

    private const val GRANT_VALID_TO_SQL = "select valid_to from delegation_grants where id = :grant"

    /** The single period-total definition (ADR-0400 D2). */
    private const val PERIOD_TOTAL_SQL = """
        select coalesce(sum(amount), 0) from delegation_payment_proposals
         where grant_id = :grant and id <> :id and decided_at > :since
           and status in ('APPROVED', 'EXECUTED') and currency = :currency
    """
}

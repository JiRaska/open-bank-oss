// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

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

    enum class Phase { CREATE, APPROVE }

    /** Completes normally when admitted; fails with [MandateRefusedException] when refused. */
    fun enforce(
        session: Mutiny.Session,
        proposal: PaymentProposal,
        phase: Phase,
        mandateRequired: Boolean,
        now: OffsetDateTime,
    ): Uni<Void> = load(session, proposal.grantId).flatMap { mandate ->
        if (mandate == null) {
            return@flatMap if (mandateRequired) refuse(MandateRefusal.MANDATE_REQUIRED) else Uni.createFrom().voidItem()
        }
        committed(session, proposal, mandate, phase, now).flatMap { committed ->
            knownPayees(session, proposal, mandate).flatMap { known ->
                val payload = proposal.payload
                val refusal = mandate.evaluate(
                    creditorIban = (payload as? PaymentProposalPayload)?.creditorIban,
                    amount = payload.amount,
                    amountCurrency = payload.currency,
                    committedInPeriod = committed,
                    knownPayeeIbans = { known },
                    now = now,
                )
                if (refusal == null) Uni.createFrom().voidItem() else refuse(refusal)
            }
        }
    }

    private fun refuse(refusal: MandateRefusal): Uni<Void> =
        Uni.createFrom().failure(MandateRefusedException(refusal))

    fun load(session: Mutiny.Session, grantId: UUID): Uni<McpSpendingMandate?> =
        session.createNativeQuery<Array<Any?>>(FIND_SQL)
            .setParameter("grant", grantId)
            .resultList
            .flatMap { rows ->
                val row = rows.singleOrNull() ?: return@flatMap Uni.createFrom().nullItem<McpSpendingMandate>()
                val id = row[0] as UUID
                session.createNativeQuery<String>(PAYEES_SQL)
                    .setParameter("mandate", id)
                    .resultList
                    .map { payees -> toMandate(row, payees.toSet()) }
            }

    private fun toMandate(row: Array<Any?>, payees: Set<String>) = McpSpendingMandate(
        id = row[0] as UUID,
        grantId = row[1] as UUID,
        currency = row[2].toString().trim(),
        maxPerPayment = row[3] as BigDecimal?,
        maxPerPeriod = row[4] as BigDecimal?,
        period = (row[5] as Number?)?.let { Duration.ofSeconds(it.toLong()) },
        payeePolicy = MandatePayeePolicy.valueOf(row[6] as String),
        listedPayeeIbans = payees,
        expiresAt = toOffset(row[7]),
        revision = (row[8] as Number).toLong(),
    )

    private fun committed(
        session: Mutiny.Session,
        proposal: PaymentProposal,
        mandate: McpSpendingMandate,
        phase: Phase,
        now: OffsetDateTime,
    ): Uni<BigDecimal> {
        val since = mandate.periodStart(now) ?: return Uni.createFrom().item(BigDecimal.ZERO)
        val query = when (phase) {
            Phase.CREATE -> session.createNativeQuery<BigDecimal>(CREATE_TOTAL_SQL).setParameter("now", now)
            Phase.APPROVE -> session.createNativeQuery<BigDecimal>(APPROVE_TOTAL_SQL)
        }
        return query.setParameter("grant", proposal.grantId)
            .setParameter("id", proposal.id)
            .setParameter("since", since)
            .singleResult
            .map { it ?: BigDecimal.ZERO }
    }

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
    }

    private fun toOffset(value: Any?): OffsetDateTime? = when (value) {
        null -> null
        is OffsetDateTime -> value
        is java.time.Instant -> value.atOffset(ZoneOffset.UTC)
        is java.time.LocalDateTime -> value.atOffset(ZoneOffset.UTC)
        is java.sql.Timestamp -> value.toInstant().atOffset(ZoneOffset.UTC)
        else -> error("unexpected timestamp type ${value.javaClass}")
    }

    const val LOCK_GRANT_FOR_APPROVAL_SQL = "select cast(id as text) from delegation_grants where id = :grant for update"
    private const val FIND_SQL = """
        select id, grant_id, currency, max_per_payment, max_per_period, period_seconds, payee_policy,
               expires_at, revision
          from mcp_spending_mandates where grant_id = :grant
    """
    private const val PAYEES_SQL = "select iban from mcp_spending_mandate_payees where mandate_id = :mandate"
    private const val KNOWN_PAYEES_SQL =
        "select iban from trusted_payees where entity_party_id = :party and status = 'ACTIVE'"

    /** At create: what is already asked for or spent in the window — open, approved, executed. */
    private const val CREATE_TOTAL_SQL = """
        select coalesce(sum(amount), 0) from delegation_payment_proposals
         where grant_id = :grant and id <> :id and created_at > :since
           and (status in ('APPROVED', 'EXECUTED') or (status = 'PENDING' and expires_at > :now))
    """

    /** At approve: only what the customer has already released in the window. */
    private const val APPROVE_TOTAL_SQL = """
        select coalesce(sum(amount), 0) from delegation_payment_proposals
         where grant_id = :grant and id <> :id and decided_at > :since
           and status in ('APPROVED', 'EXECUTED')
    """
}

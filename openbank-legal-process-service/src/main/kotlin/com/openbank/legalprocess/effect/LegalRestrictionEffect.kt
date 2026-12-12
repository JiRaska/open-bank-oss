// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.openbank.legalprocess.case.LegalInstrumentKind
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.LegalKind
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionIdentity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RestrictionSource
import com.openbank.libs.restriction.TippingOffClass
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/**
 * ADR-0397 D1/D2: the restriction an instrument's legal effect drives. INFO_REQUEST produces a
 * disclosure, never a restriction; ESTATE and CRIMINAL_SEIZURE are not modelled as instruments yet.
 */
internal fun LegalInstrumentKind.restrictionKind(): LegalKind = when (this) {
    LegalInstrumentKind.ENFORCEMENT -> LegalKind.ENFORCEMENT
    LegalInstrumentKind.INSOLVENCY -> LegalKind.INSOLVENCY
    LegalInstrumentKind.INFO_REQUEST -> throw IllegalArgumentException("An information request produces no restriction")
}

internal enum class EffectScopeType { PARTY, ACCOUNT, POCKET }

/** What a maker may propose. PENDING is a projection state of the shared type, never a decision. */
internal enum class ProposedDisposition(val disposition: RestrictionDisposition) {
    HOLD(RestrictionDisposition.HOLD),
    RELEASE(RestrictionDisposition.RELEASE),
}

internal data class EffectScope(val type: EffectScopeType, val id: UUID, val currency: CurrencyCode?) {
    init {
        require((type == EffectScopeType.POCKET) == (currency != null)) { "Only a pocket scope names a currency" }
    }

    fun toDomain(): RestrictionScope = when (type) {
        EffectScopeType.PARTY -> RestrictionScope.Party(id)
        EffectScopeType.ACCOUNT -> RestrictionScope.Account(id)
        EffectScopeType.POCKET -> RestrictionScope.Pocket(id, checkNotNull(currency))
    }
}

/** FULL, or a positive amount in the pocket's currency. Absent for a RELEASE. */
internal sealed interface EffectExtent {
    data object Full : EffectExtent

    data class Limited(val value: BigDecimal, val currency: CurrencyCode) : EffectExtent {
        init {
            require(value.signum() > 0 && value.stripTrailingZeros().scale() <= MAX_SCALE) {
                "Extent must be positive with at most $MAX_SCALE decimals"
            }
        }
    }

    companion object {
        const val MAX_SCALE = 4
    }
}

/**
 * Every effect-driving field of one restriction revision. The maker proposes these terms, the
 * checker confirms the same [contentSha256]; nothing outside them reaches the ledger or the topic.
 */
internal data class RestrictionTerms(
    val restrictionId: UUID,
    val revision: Long,
    val legalKind: LegalKind,
    val scope: EffectScope,
    val disposition: RestrictionDisposition,
    val extent: EffectExtent?,
    val tippingOff: TippingOffClass,
    val caseId: UUID,
    val instrumentId: UUID,
    val instrumentRevision: Int,
) {
    init {
        require(revision >= 1) { "Revision must be positive" }
        require(disposition != RestrictionDisposition.PENDING) { "A legal effect is proposed as HOLD or RELEASE" }
        require((disposition == RestrictionDisposition.HOLD) == (extent != null)) { "Only a HOLD states an extent" }
        if (extent is EffectExtent.Limited) {
            require(scope.type == EffectScopeType.POCKET && scope.currency == extent.currency) {
                "An amount requires a pocket scope in the same currency"
            }
        }
        // Validate against the shared type now, so an unprojectable revision is never proposed.
        toRestriction()
    }

    /** Canonical, length-prefixed SHA-256 over every effect-driving field and the instrument it rests on. */
    val contentSha256: String
        get() = digest(
            listOf(
                restrictionId.toString(),
                revision.toString(),
                legalKind.name,
                scope.type.name,
                scope.id.toString(),
                scope.currency?.code,
                disposition.name,
                when (extent) {
                    null -> null
                    EffectExtent.Full -> "FULL"
                    is EffectExtent.Limited -> "LIMITED"
                },
                (extent as? EffectExtent.Limited)?.value?.stripTrailingZeros()?.toPlainString(),
                (extent as? EffectExtent.Limited)?.currency?.code,
                tippingOff.name,
                caseId.toString(),
                instrumentId.toString(),
                instrumentRevision.toString(),
            ),
        )

    fun toRestriction(): Restriction = Restriction(
        identity = RestrictionIdentity(restrictionId, RestrictionSource.LEGAL, scope.toDomain(), legalKind),
        revision = revision,
        disposition = disposition,
        amount = when (extent) {
            null -> null
            EffectExtent.Full -> RestrictionAmount.Full
            is EffectExtent.Limited -> RestrictionAmount.Limited(extent.value, extent.currency)
        },
        protectedAmount = null,
        tippingOff = tippingOff,
        contentSha256 = contentSha256,
    )
}

/**
 * The stripped wire snapshot, schema version 1, shared by the ledger PUT and the topic. Built from a
 * [Restriction], never from the case: no reason code, no case or authority reference, no party name,
 * no representation reference. `source` and `legalKind` are carried because both in-tree readers
 * (the ledger fence and account-service's projection) require them to rebuild the shared type.
 */
internal object RestrictionWire {
    const val SCHEMA_VERSION = 1

    fun ledgerBody(r: Restriction): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to SCHEMA_VERSION,
        "revision" to r.revision,
        "source" to r.identity.source.name,
        "scope" to scope(r.identity.scope),
        "legalKind" to r.identity.legalKind?.name,
        "disposition" to r.disposition.name,
        "amount" to r.amount?.let(::amount),
        "tippingOff" to r.tippingOff.name,
        "contentSha256" to r.contentSha256,
    )

    /** Topic record: the ledger body plus the key and the producer watermark account-service requires. */
    fun topicRecord(r: Restriction, watermark: Instant): Map<String, Any?> =
        linkedMapOf<String, Any?>("restrictionId" to r.restrictionId.toString()) + ledgerBody(r) +
            ("watermark" to watermark.toString())

    private fun scope(s: RestrictionScope): Map<String, Any?> = when (s) {
        is RestrictionScope.Party -> mapOf("type" to "PARTY", "id" to s.partyId.toString())
        is RestrictionScope.Account -> mapOf("type" to "ACCOUNT", "id" to s.accountId.toString())
        is RestrictionScope.Pocket -> mapOf(
            "type" to "POCKET",
            "id" to s.accountId.toString(),
            "currency" to s.currency.code,
        )
    }

    private fun amount(a: RestrictionAmount): Map<String, Any?> = when (a) {
        RestrictionAmount.Full -> mapOf("type" to "FULL")
        is RestrictionAmount.Limited -> mapOf(
            "type" to "LIMITED",
            "value" to a.value,
            "currency" to a.currency.code,
        )
    }
}

internal enum class OutboxTarget { TOPIC, LEDGER }

internal data class RestrictionRevisionView(
    val revision: Long,
    val disposition: RestrictionDisposition,
    val extentType: String?,
    val extentValue: BigDecimal?,
    val extentCurrency: String?,
    val instrumentRevision: Int,
    val contentSha256: String,
    val proposedBy: String,
    val proposedAt: Instant,
    val confirmedBy: String?,
    val confirmedAt: Instant?,
)

/** Projection status per confirmed revision: "effect pending" until both targets delivered it. */
internal data class RestrictionDeliveryView(
    val revision: Long,
    val target: OutboxTarget,
    val attempts: Int,
    val delivered: Boolean,
    val outcome: String?,
    val failed: Boolean,
)

internal data class RestrictionEffectView(
    val restrictionId: UUID,
    val caseId: UUID,
    val instrumentId: UUID,
    val legalKind: LegalKind,
    val scopeType: EffectScopeType,
    val scopeId: UUID,
    val scopeCurrency: String?,
    val tippingOff: TippingOffClass,
    val currentRevision: Long,
    val confirmedRevision: Long?,
    val effectPending: Boolean,
    val revisions: List<RestrictionRevisionView>,
    val deliveries: List<RestrictionDeliveryView>,
)

internal class RestrictionEffectConflict(message: String) : RuntimeException(message)

internal class FourEyesViolation : RuntimeException("The confirmer must be a different person than the proposer")

private fun digest(fields: List<String?>): String {
    val sha = MessageDigest.getInstance("SHA-256")
    fields.forEach { field ->
        val bytes = field?.toByteArray(StandardCharsets.UTF_8)
        sha.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes?.size ?: -1).array())
        if (bytes != null) sha.update(bytes)
    }
    return HexFormat.of().formatHex(sha.digest())
}

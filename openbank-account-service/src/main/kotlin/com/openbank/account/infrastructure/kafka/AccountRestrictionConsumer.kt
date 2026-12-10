// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.kafka

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.application.usecase.AccountRestrictionConflictException
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.LegalKind
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionIdentity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RestrictionSource
import com.openbank.libs.restriction.RevisionOutcome
import com.openbank.libs.restriction.TippingOffClass
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.kafka.api.IncomingKafkaRecordMetadata
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.eclipse.microprofile.reactive.messaging.Message
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Internal ADR-0397 D2 standing projection; this consumer has no enforcement or freeze side effect. */
@ApplicationScoped
class AccountRestrictionConsumer(
    private val projection: AccountRestrictionProjection,
    private val failures: AccountRestrictionFailureStore,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = Logger.getLogger(AccountRestrictionConsumer::class.java)

    @Incoming("restriction-snapshots-in")
    @Suppress("TooGenericExceptionCaught")
    suspend fun consumeSnapshot(message: Message<String>) {
        val metadata = message.getMetadata(IncomingKafkaRecordMetadata::class.java).orElse(null)
        if (metadata == null) {
            log.warn("Restriction snapshot has no broker source metadata; settlement remains pending")
            awaitCancellation()
        }
        try {
            consume(message.payload, SourceOffset(metadata.topic, metadata.partition, metadata.offset))
            Uni.createFrom().completionStage(message.ack()).awaitSuspending()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            Uni.createFrom().completionStage(message.nack(failure)).awaitSuspending()
        }
    }

    /** Direct-call seam for projection tests; broker calls always carry a durable source offset. */
    // Every persistence failure is transient until the bounded retry is exhausted.
    @Suppress("TooGenericExceptionCaught", "ThrowsCount")
    suspend fun consume(payload: String, source: SourceOffset? = null): RevisionOutcome? {
        val incoming = runCatching {
            val request = objectMapper.readValue(payload, AccountRestrictionSnapshotRequest::class.java)
            AccountRestriction(request.toDomain(), request.watermark(), clock.instant())
        }.getOrElse {
            recordFailure(source)
            log.warnf("Dropping unprocessable restriction snapshot (%s)", it.javaClass.simpleName)
            return null
        }
        var attempt = 1
        while (true) {
            try {
                return projection.project(incoming)
            } catch (e: AccountRestrictionConflictException) {
                recordFailure(source)
                throw e
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (e: Exception) {
                if (attempt >= MAX_ATTEMPTS) {
                    recordFailure(source)
                    log.errorf(
                        e,
                        "Restriction %s projection failed after %d attempts; the record is nacked",
                        incoming.restriction.restrictionId,
                        attempt,
                    )
                    throw e
                }
                log.warnf(
                    "Restriction %s projection attempt %d/%d failed (%s); retrying",
                    incoming.restriction.restrictionId,
                    attempt,
                    MAX_ATTEMPTS,
                    e.javaClass.simpleName,
                )
                delay(RETRY_BACKOFF_MS * attempt)
                attempt++
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun recordFailure(source: SourceOffset?) {
        if (source == null) return
        var backoffMs = RETRY_BACKOFF_MS
        while (true) {
            try {
                failures.record(source.topic, source.partition, source.offset)
                return
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                log.warnf(
                    "Restriction barrier write failed (%s); retrying without settling the message",
                    failure.javaClass.simpleName,
                )
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BARRIER_BACKOFF_MS)
            }
        }
    }

    data class SourceOffset(val topic: String, val partition: Int, val offset: Long)

    private companion object {
        const val MAX_ATTEMPTS = 4
        const val RETRY_BACKOFF_MS = 500L
        const val MAX_BARRIER_BACKOFF_MS = 10_000L
    }
}

internal data class AccountRestrictionSnapshotRequest(
    val schemaVersion: Int? = null,
    val restrictionId: UUID? = null,
    val revision: Long? = null,
    val source: String? = null,
    val scope: AccountRestrictionScopeDto? = null,
    val legalKind: String? = null,
    val representationRef: UUID? = null,
    val disposition: String? = null,
    val amount: AccountRestrictionAmountDto? = null,
    val protectedAmount: AccountRestrictionAmountDto? = null,
    val tippingOff: String? = null,
    val contentSha256: String? = null,
    val watermark: String? = null,
) {
    @get:JsonIgnore
    val undeclared: MutableSet<String> = sortedSetOf()

    @JsonAnySetter
    fun undeclared(name: String, @Suppress("UNUSED_PARAMETER") value: Any?) {
        undeclared += name
    }

    fun toDomain(): Restriction {
        require(schemaVersion == SCHEMA_VERSION) { "schemaVersion must be $SCHEMA_VERSION" }
        require(undeclared.isEmpty()) { "unknown field(s) $undeclared; a reason code stays with the owner" }
        val scope = requireNotNull(scope) { "scope is required" }
        require(scope.undeclared.isEmpty()) { "unknown scope field(s) ${scope.undeclared}" }
        val scopeId = requireNotNull(scope.id) { "scope.id is required" }
        return Restriction(
            identity = RestrictionIdentity(
                restrictionId = requireNotNull(restrictionId) { "restrictionId is required" },
                source = enumOf<RestrictionSource>(source, "source"),
                scope = when (scope.type) {
                    "PARTY" -> RestrictionScope.Party(scopeId)
                    "ACCOUNT" -> RestrictionScope.Account(scopeId)
                    "POCKET" -> RestrictionScope.Pocket(scopeId, currency(scope.currency, "scope.currency"))
                    else -> throw IllegalArgumentException("scope.type must be PARTY, ACCOUNT or POCKET")
                },
                legalKind = legalKind?.let { enumOf<LegalKind>(it, "legalKind") },
            ),
            revision = requireNotNull(revision) { "revision is required" },
            disposition = enumOf<RestrictionDisposition>(disposition, "disposition"),
            amount = amount?.toDomain("amount"),
            protectedAmount = protectedAmount?.let {
                it.toDomain("protectedAmount") as? RestrictionAmount.Limited
                    ?: throw IllegalArgumentException("protectedAmount must be LIMITED")
            },
            tippingOff = enumOf<TippingOffClass>(tippingOff, "tippingOff"),
            contentSha256 = requireNotNull(contentSha256) { "contentSha256 is required" },
            representationRef = representationRef,
        )
    }

    fun watermark(): Instant = runCatching {
        Instant.parse(requireNotNull(watermark) { "watermark is required" })
    }.getOrElse { throw IllegalArgumentException("watermark must be an ISO-8601 instant") }

    private fun AccountRestrictionAmountDto.toDomain(field: String): RestrictionAmount {
        require(undeclared.isEmpty()) { "unknown $field field(s) $undeclared" }
        return when (type) {
            "FULL" -> RestrictionAmount.Full
            "LIMITED" -> {
                val amount = requireNotNull(value) { "$field.value is required" }
                require(amount.stripTrailingZeros().scale() <= MAX_SCALE) {
                    "amounts carry at most $MAX_SCALE decimal places"
                }
                RestrictionAmount.Limited(amount, currency(currency, "$field.currency"))
            }
            else -> throw IllegalArgumentException("$field.type must be FULL or LIMITED")
        }
    }

    private fun currency(value: String?, field: String): CurrencyCode =
        CurrencyCode.of(requireNotNull(value) { "$field is required" })

    private inline fun <reified E : Enum<E>> enumOf(value: String?, field: String): E =
        enumValues<E>().firstOrNull { it.name == value }
            ?: throw IllegalArgumentException("$field must be one of ${enumValues<E>().joinToString()}")

    private companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_SCALE = 4
    }
}

internal data class AccountRestrictionScopeDto(
    val type: String? = null,
    val id: UUID? = null,
    val currency: String? = null,
) {
    @get:JsonIgnore
    val undeclared: MutableSet<String> = sortedSetOf()

    @JsonAnySetter
    fun undeclared(name: String, @Suppress("UNUSED_PARAMETER") value: Any?) {
        undeclared += name
    }
}

internal data class AccountRestrictionAmountDto(
    val type: String? = null,
    val value: BigDecimal? = null,
    val currency: String? = null,
) {
    @get:JsonIgnore
    val undeclared: MutableSet<String> = sortedSetOf()

    @JsonAnySetter
    fun undeclared(name: String, @Suppress("UNUSED_PARAMETER") value: Any?) {
        undeclared += name
    }
}

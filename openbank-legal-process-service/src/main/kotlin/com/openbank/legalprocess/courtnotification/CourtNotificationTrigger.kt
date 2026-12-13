// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.courtnotification

import com.fasterxml.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID

/** Which §304c(1) duty an account-service event raises. */
enum class CourtNotificationKind {
    /** A protected account was established: the courts enforcing against the debtor are told. */
    ESTABLISHED,

    /** The debtor holds more than one protected account here: the courts are told within 7 days. */
    DUPLICATE,
}

/** One account-service event that obliges the bank to notify courts. */
data class CourtNotificationTrigger(
    val eventId: UUID,
    val kind: CourtNotificationKind,
    val requestId: UUID,
    val partyId: UUID,
    val accountId: UUID,
    val otherAccountId: UUID?,
    val dueDate: LocalDate,
)

/** The record is one of ours but cannot be read. Thrown so the connector dead-letters it. */
class MalformedCourtNotificationEvent : IllegalArgumentException("malformed protected-account event")

/**
 * Pure decoding of the two account-service events (see `ProtectedAccountEvents.kt` there). Every
 * other event type on the topic is not ours and yields null. Field values never reach a log or an
 * exception message.
 */
object CourtNotificationEvents {
    const val ESTABLISHED = "ProtectedAccountEstablished"
    const val DUPLICATE = "ProtectedAccountDuplicateDetected"
    val TYPES = setOf(ESTABLISHED, DUPLICATE)

    /**
     * @param establishedDays calendar days after establishment within which the courts are told.
     *   The statute fixes seven days only for the duplicate notice; this is an engineering default
     *   awaiting counsel (see the service CLAUDE.md open questions).
     */
    fun decode(
        eventType: String?,
        eventId: String?,
        payload: JsonNode,
        establishedDays: Long,
    ): CourtNotificationTrigger? {
        if (eventType !in TYPES) return null
        return try {
            val id = UUID.fromString(requireNotNull(eventId))
            val requestId = uuid(payload, "aggregateId")
            val partyId = uuid(payload, "partyId")
            val accountId = uuid(payload, "accountId")
            when (eventType) {
                ESTABLISHED -> CourtNotificationTrigger(
                    id,
                    CourtNotificationKind.ESTABLISHED,
                    requestId,
                    partyId,
                    accountId,
                    null,
                    date(payload, "establishedOn").plusDays(establishedDays),
                )
                else -> CourtNotificationTrigger(
                    id,
                    CourtNotificationKind.DUPLICATE,
                    requestId,
                    partyId,
                    accountId,
                    uuid(payload, "otherProtectedAccountId"),
                    date(payload, "courtsNotifyBy"),
                )
            }
        } catch (_: IllegalArgumentException) {
            throw MalformedCourtNotificationEvent()
        } catch (_: java.time.DateTimeException) {
            throw MalformedCourtNotificationEvent()
        }
    }

    private fun uuid(node: JsonNode, field: String): UUID {
        val value = node.path(field)
        require(value.isTextual)
        return UUID.fromString(value.asText())
    }

    private fun date(node: JsonNode, field: String): LocalDate {
        val value = node.path(field)
        require(value.isTextual)
        return LocalDate.parse(value.asText())
    }
}

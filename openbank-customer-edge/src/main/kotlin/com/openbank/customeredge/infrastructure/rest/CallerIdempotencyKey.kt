// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge.infrastructure.rest

import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.UUID

/**
 * The idempotency key sent to transaction-service for a key the CALLER chose.
 *
 * transaction-service keeps one key namespace for every client, and back-office services build
 * their keys from a textual prefix plus business identifiers. A caller key is therefore never
 * forwarded as free text: it is replaced by a digest bound to the authenticated party, under a
 * prefix no other producer uses. The same party and key always give the same result, so a retry
 * still replays.
 *
 * A UUID is forwarded unchanged. So is the app's day-scoped autopilot key
 * (`autopilot-<suggestion>-<amount>-<date>`) while its date is before the cutover: a client may hold
 * such a key across the rollout, and a changed form would book it a second time. From the cutover
 * date on it is scoped like any other key. The choice depends only on the key itself, so one key
 * always takes one form, on every pod and however late the retry arrives.
 */
internal object CallerIdempotencyKey {
    const val PREFIX = "cust-v1:"

    /** Must be later than the day the edge carrying the cutover is rolled out. */
    const val DEFAULT_AUTOPILOT_SCOPE_FROM = "2027-02-01"

    private val UUID_SHAPE =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val AUTOPILOT_SHAPE = Regex("autopilot-[A-Za-z0-9_]{1,40}-[0-9]{1,9}-([0-9]{4}-[0-9]{2}-[0-9]{2})")

    /** Null when the caller sent no usable key. */
    fun scoped(partyId: UUID, callerKey: String?, autopilotScopeFrom: LocalDate): String? {
        val key = callerKey?.takeIf { it.isNotBlank() } ?: return null
        if (UUID_SHAPE.matches(key) || isAutopilotBefore(key, autopilotScopeFrom)) return key
        // A party id has a fixed length and holds no '|', so the joined form is unambiguous.
        val digest = MessageDigest.getInstance("SHA-256").digest("$partyId|$key".toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun isAutopilotBefore(key: String, cutover: LocalDate): Boolean {
        val day = AUTOPILOT_SHAPE.matchEntire(key)?.groupValues?.get(1) ?: return false
        return try {
            LocalDate.parse(day).isBefore(cutover)
        } catch (_: DateTimeParseException) {
            false
        }
    }
}

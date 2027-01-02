// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge.infrastructure.rest

import java.security.MessageDigest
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
 * Two shapes are forwarded unchanged because no back-office key can take them and clients already
 * hold them across a rollout: a UUID, and the app's day-scoped autopilot key
 * (`autopilot-<suggestion>-<amount>-<date>`), which a changed form would book a second time.
 */
internal object CallerIdempotencyKey {
    const val PREFIX = "cust-v1:"

    private val UUID_SHAPE =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val AUTOPILOT_SHAPE = Regex("autopilot-[A-Za-z0-9_]{1,40}-[0-9]{1,9}-[0-9]{4}-[0-9]{2}-[0-9]{2}")

    /** Null when the caller sent no usable key. */
    fun scoped(partyId: UUID, callerKey: String?): String? {
        val key = callerKey?.takeIf { it.isNotBlank() } ?: return null
        if (UUID_SHAPE.matches(key) || AUTOPILOT_SHAPE.matches(key)) return key
        // A party id has a fixed length and holds no '|', so the joined form is unambiguous.
        val digest = MessageDigest.getInstance("SHA-256").digest("$partyId|$key".toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }
}

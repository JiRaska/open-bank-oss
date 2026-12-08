// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import java.time.OffsetDateTime
import java.util.UUID

data class CustomerMcpConnectSelection(val accounts: List<CustomerMcpConnectAccountScope?>) {
    internal fun validateElements() {
        accounts.forEachIndexed { accountIndex, account ->
            val scope = requireNotNull(account) { "accounts[$accountIndex] is required" }
            scope.capabilities.forEachIndexed { capabilityIndex, capability ->
                requireNotNull(capability) { "accounts[$accountIndex].capabilities[$capabilityIndex] is required" }
            }
        }
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class CustomerMcpConnectAccountScope(val accountId: UUID, val capabilities: List<String?>)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CustomerMcpConnectRequests(val requests: List<CustomerMcpConnectReview>)

@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class CustomerMcpConnectReview(
    val requestRef: String,
    val partyId: UUID,
    val clientId: String,
    val redirectHost: String,
    val resource: String,
    val scopes: List<String>,
    val parJkt: String?,
    val expiresAtEpochSecond: Long,
    val status: String,
    val accounts: List<CustomerMcpConnectAccountScope>,
    val challengeId: UUID? = null,
    val approvalRequestId: String? = null,
    val contextSha256: String? = null,
    val parBinding: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CustomerMcpConnections(val connections: List<CustomerMcpConnection>)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CustomerMcpConnection(
    val connectionId: UUID,
    val partyId: UUID,
    val clientId: String,
    val resource: String,
    val expiresAtEpochSecond: Long,
    val status: CustomerMcpConnectionStatus,
    val accounts: List<CustomerMcpConnectAccountScope>,
    /** Display name captured with the connection's grants (#16650); null when none was configured. */
    val clientName: String? = null,
    /** Last tool call, at most ~5 minutes stale (#16650); null when never used. */
    val lastUsedAtEpochSecond: Long? = null,
)

enum class CustomerMcpConnectionStatus {
    ACTIVE,
    REVOKED,
    EXPIRED,
}

/**
 * One page of a connection's recent tool calls (#16650). Read into these closed types and written
 * back out, so the app only ever receives the four fields the edge contract names: an upstream
 * field the edge does not know is dropped, and an entry that does not look like a registered tool
 * call fails the whole page (the caller answers 503 rather than relaying it).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class CustomerMcpConnectionActivityPage(
    val entries: List<CustomerMcpConnectionActivityEntry>,
    val nextCursor: String?,
) {
    internal fun isWellFormed(maxEntries: Int): Boolean = entries.size <= maxEntries &&
        entries.all { it.isWellFormed() } &&
        (nextCursor == null || ACTIVITY_CURSOR.matches(nextCursor))

    companion object {
        /** The owner's opaque keyset cursor is unpadded base64url, at most 64 characters. */
        val ACTIVITY_CURSOR = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class CustomerMcpConnectionActivityEntry(
    val occurredAt: String,
    val tool: String,
    val capability: String,
    val outcome: String,
) {
    internal fun isWellFormed(): Boolean = TOOL.matches(tool) &&
        CAPABILITY.matches(capability) &&
        outcome in OUTCOMES &&
        runCatching { OffsetDateTime.parse(occurredAt) }.isSuccess

    private companion object {
        val TOOL = Regex("^[a-z][a-z0-9_]{0,63}$")
        val CAPABILITY = Regex("^[A-Z][A-Z0-9_]{0,63}$")

        /**
         * delegation-service's closed outcome vocabulary, checked for membership only. The edge
         * never branches on it, so it carries a validated String rather than a second copy of the
         * owning service's enum (rules.yaml: enum_reference_data).
         */
        val OUTCOMES = setOf("ALLOWED", "DENIED", "FAILED", "PROPOSED")
    }
}

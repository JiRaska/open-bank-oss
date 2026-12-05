// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.domain.model

import java.util.UUID

/** ADR-0400 D7 — the closed set of non-human initiation channels a payment can be marked with. */
enum class InitiationChannel {
    /** The customer approved, with SCA in the bank app, a proposal a connected MCP assistant made. */
    MCP_PROPOSAL,
}

/**
 * ADR-0400 D7 — WHERE a payment came from, as references only, so disputes and fraud can see that a
 * connected assistant originated it without the rail holding anything about the assistant. No
 * payee, amount or reference is duplicated here; delegation-service resolves the rest from
 * [proposalId] under its own authorization. Asserted only by the verified customer-edge workload.
 */
data class InitiationOrigin(
    val channel: InitiationChannel,
    val proposalId: UUID,
    val mcpClientId: String,
    val mandateId: UUID? = null,
    val mandateRevision: Long? = null,
) {
    init {
        require(CLIENT_ID.matches(mcpClientId)) { "mcpClientId must be 1..$MAX_CLIENT_ID printable characters" }
        require((mandateId == null) == (mandateRevision == null)) { "mandateId and mandateRevision go together" }
        require(mandateRevision == null || mandateRevision >= 0) { "mandateRevision must not be negative" }
    }

    companion object {
        const val MAX_CLIENT_ID = 255
        private val CLIENT_ID = Regex("^[A-Za-z0-9._:-]{1,$MAX_CLIENT_ID}$")
    }
}

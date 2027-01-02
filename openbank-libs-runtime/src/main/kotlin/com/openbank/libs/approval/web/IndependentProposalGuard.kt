// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.approval.web

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.idempotency.IdempotencyKeyReusedException
import com.openbank.libs.idempotency.IdempotencyKeys
import com.openbank.libs.idempotency.IdempotencyRequestInProgressException
import com.openbank.libs.idempotency.IdempotencyScope
import com.openbank.libs.idempotency.IdempotencyStore
import com.openbank.libs.idempotency.RequestFingerprints
import com.openbank.libs.idempotency.ReserveResult
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Clock
import java.util.UUID

private val MACHINE_OR_DEMO = setOf("ROLE_API", "ROLE_DEMO")
private const val MAX_SESSION_AGE = 300L
private fun forbidden(): Nothing = throw ForbiddenException()

internal data class ProposalActor(val subject: UUID, val person: String)

internal fun verifiedProposer(identity: SecurityIdentity, clock: Clock): ProposalActor {
    val token = identity.principal as? JsonWebToken ?: forbidden()
    if (!ServiceAccountIdentity.isInteractiveHumanToken(token)) forbidden()
    if (identity.roles.any { it in MACHINE_OR_DEMO }) forbidden()
    val account = runCatching { UUID.fromString(token.subject) }.getOrNull() ?: forbidden()
    val evidence = StaffIdentities.from(token)
    val time = token.getClaim<Any?>("auth_time")?.toString()?.toLongOrNull() ?: forbidden()
    val now = clock.instant().epochSecond
    if (!evidence.strongAuth || token.getClaim<Any?>("acr") != "passkey-stepup") forbidden()
    if (time !in (now - MAX_SESSION_AGE)..now) forbidden()
    return ProposalActor(account, evidence.person ?: forbidden())
}

/**
 * Reserve before a proposal can be parked. Redis survives process restarts. A lost
 * acknowledgement, cancellation or failed receipt write might follow a successful enqueue.
 * Keep the reservation through the replay window so a retry cannot queue a second vote.
 * Only service-created references and digests, never request bodies, reach the replay cache.
 */
class IndependentProposalGuard(
    private val mapper: ObjectMapper,
    private val idempotencyStore: IdempotencyStore,
    private val service: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    suspend fun replay(
        identity: SecurityIdentity,
        idempotencyKey: String?,
        path: String,
        body: Any,
        status: Int,
        action: suspend () -> Any,
    ): Response {
        val actor = verifiedProposer(identity, clock)
        val key = requiredKey(idempotencyKey)
        val scope = IdempotencyScope(service, actor.subject.toString())
        val fingerprint = RequestFingerprints.of(mapper, "POST", path, listOf(actor.person, body))
        val window = IdempotencyStore.DEFAULT_RECORD_TTL_SECONDS
        return when (val claim = idempotencyStore.reserve(scope, key, fingerprint, window)) {
            ReserveResult.Mismatch -> throw IdempotencyKeyReusedException()

            ReserveResult.InFlight -> throw IdempotencyRequestInProgressException()

            is ReserveResult.Replay -> reply(claim.record.statusCode, claim.record.responseBody, true)

            ReserveResult.Reserved -> {
                val receipt = action()
                check(receipt is LifecycleReceipt || receipt is PaymentProposalReceipt)
                val response = mapper.writeValueAsString(receipt)
                idempotencyStore.save(scope, key, fingerprint, status, response, window)
                reply(status, receipt, false)
            }
        }
    }

    private fun requiredKey(key: String?): String {
        if (key == null) throw BadRequestException("Idempotency-Key required")
        try {
            IdempotencyKeys.requireValid(key)
        } catch (_: IllegalArgumentException) {
            throw BadRequestException("Invalid Idempotency-Key")
        }
        return key
    }

    private fun reply(status: Int, receipt: Any, replay: Boolean): Response {
        val builder = Response.status(status).entity(receipt).header("Cache-Control", "no-store")
        if (replay) builder.header("X-Idempotency-Replayed", "true")
        return builder.build()
    }
}

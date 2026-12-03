// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.McpGrantPausePort
import com.openbank.delegation.application.port.out.ScaChallengeClient
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationGranteeType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.delegation.domain.model.McpAnomalyPausePolicy
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** What the app shows and the device signs before resuming an auto-paused connection. */
data class McpResumeContext(
    val connectionId: UUID,
    /** `mcp-resume:<connection id>`: the SCA challenge's approvalRequestId. */
    val approvalRequestId: String,
    /** SHA-256 over the paused grants (id, lifecycle revision, pause reason): the challenge's payloadSha256. */
    val payloadSha256: String,
    /** The bounded pause patterns, for the explanation on the resume screen. */
    val patterns: List<String>,
)

/**
 * The customer's own way back from an anomaly auto-pause: one SCA approval in the app.
 *
 * Only grants SUSPENDED with the `mcp-anomaly-auto-pause:` reason are resumable here. A suspension
 * by an operator, a kill switch or a fraud/AML signal carries another reason and is refused, so
 * this path can never undo a bank decision. The challenge must be purpose MCP_CLIENT_RESUME and is
 * dynamic-linked by sca-service to `mcp-resume:<connection id>` and to a hash that includes each
 * paused grant's lifecycle revision and reason: an approval for one pause cannot release a later
 * pause of the same connection, nor another connection. Reinstatement is a compare-and-set on the
 * exact (grant, revision) set the approval was bound to ([McpGrantPausePort.resumeAutoPaused]).
 *
 * Order matters and is deliberate: the SCA challenge is SPENT before the compare-and-set. If the
 * state moved in between (re-pause, bank hold, revocation), the CAS refuses (409) and that approval
 * is consumed — the customer starts again with a fresh one. The opposite order would let one
 * approval be replayed against a later state.
 */
@ApplicationScoped
class McpGrantResumeService(
    private val grants: DelegationRepository,
    private val sca: ScaChallengeClient,
    private val pauses: McpGrantPausePort,
) {
    suspend fun context(partyId: UUID, connectionId: UUID): McpResumeContext {
        val paused = pausedGrants(partyId, connectionId)
        requireNoBankHold(partyId, connectionId)
        return McpResumeContext(
            connectionId = connectionId,
            approvalRequestId = approvalRequestId(connectionId),
            payloadSha256 = payloadSha256(connectionId, paused),
            patterns = paused.flatMap { patternsOf(it) }.distinct().sorted(),
        )
    }

    suspend fun resume(partyId: UUID, connectionId: UUID, scaChallengeId: UUID) {
        val paused = pausedGrants(partyId, connectionId)
        requireNoBankHold(partyId, connectionId)
        val challenge = scaStep("resume challenge $scaChallengeId could not be verified") {
            sca.getChallenge(scaChallengeId)
        }
        if (challenge.partyId != partyId || challenge.purpose != SCA_PURPOSE) {
            throw DelegationScaException("resume challenge ${challenge.id} does not match party or purpose")
        }
        // sca-service spends it only if the device signed exactly this connection and payload.
        scaStep("resume challenge $scaChallengeId could not be spent") {
            sca.consumeChallenge(
                scaChallengeId,
                partyId,
                approvalRequestId = approvalRequestId(connectionId),
                payloadSha256 = payloadSha256(connectionId, paused),
            )
        }
        if (!pauses.resumeAutoPaused(partyId, paused.associate { it.id to it.lifecycleRevision })) {
            throw McpResumeConflictException(connectionId)
        }
        LOG.infof(
            "mcp connection %s resumed by its customer after an auto-pause (%d grants)",
            connectionId,
            paused.size,
        )
    }

    /** A bank decision on this connection always wins over the customer's resume. */
    private suspend fun requireNoBankHold(partyId: UUID, connectionId: UUID) {
        if (pauses.hasBankHold(partyId, connectionId)) throw McpResumeNotAvailableException(connectionId)
    }

    /** Any sca-service failure refuses the resume; caller cancellation is not a failure. */
    private suspend fun <T> scaStep(message: String, call: suspend () -> T): T = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        throw DelegationScaException(message, e)
    }

    /**
     * The customer's own MCP grants on [connectionId] that the anomaly policy paused. Another
     * party's connection, an unknown one, and one with nothing auto-paused all read as not found.
     */
    private suspend fun pausedGrants(partyId: UUID, connectionId: UUID): List<DelegationGrant> =
        grants.findByGrantorId(partyId)
            .filter {
                it.granteeType == DelegationGranteeType.MCP_CLIENT &&
                    it.mcpConnectionId == connectionId &&
                    it.status == DelegationStatus.SUSPENDED &&
                    McpAnomalyPausePolicy.isAutoPause(it.closedReason)
            }
            .sortedBy { it.id }
            .ifEmpty { throw McpResumeNotAvailableException(connectionId) }

    private fun patternsOf(grant: DelegationGrant): List<String> =
        grant.closedReason.orEmpty().removePrefix(McpAnomalyPausePolicy.REASON_PREFIX).split('+').filter {
            it.isNotBlank()
        }

    companion object {
        const val SCA_PURPOSE = "MCP_CLIENT_RESUME"
        private const val PREFIX = "mcp-resume:"
        private const val DOMAIN = "openbank.mcp-resume.v1"
        private val LOG: Logger = Logger.getLogger(McpGrantResumeService::class.java)

        fun approvalRequestId(connectionId: UUID): String = PREFIX + connectionId

        fun payloadSha256(connectionId: UUID, paused: List<DelegationGrant>): String {
            val canonical = buildString {
                append(DOMAIN).append('\n').append(connectionId).append('\n')
                paused.sortedBy { it.id }.forEach {
                    append(
                        it.id,
                    ).append('|').append(it.lifecycleRevision).append('|').append(it.closedReason).append('\n')
                }
            }
            return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

/** Nothing on this connection is auto-paused for this customer (or it is not theirs): a 404. */
class McpResumeNotAvailableException(connectionId: UUID) :
    RuntimeException("no auto-paused MCP connection $connectionId for this customer")

/** A paused grant changed between the approval and the resume; the customer starts again. A 409. */
class McpResumeConflictException(connectionId: UUID) :
    IllegalStateException("MCP connection $connectionId changed while it was being resumed")

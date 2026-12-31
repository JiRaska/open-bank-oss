// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.infrastructure.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.openbank.finrep.domain.error.FinrepErrorCode
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.DomainException
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.error.UpstreamFailure
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.WebApplicationException
import kotlin.coroutines.cancellation.CancellationException

/**
 * One service finrep reads figures from. Every way the read can fail is typed as that service's
 * failure: a plain `require` or `check` would reach the shared mappers as 400 or 422, and an error
 * status of the service would be passed on. Each of those blames the caller.
 *
 * The reason goes to the log only; the caller sees the catalogue title.
 */
internal enum class UpstreamSource(
    private val answerUnusable: FinrepErrorCode,
    private val readUnavailable: FinrepErrorCode,
    /** What a 409 of this service means to the caller; null when it means nothing to them. */
    private val conflict: FinrepErrorCode? = null,
) {
    LEDGER(
        FinrepErrorCode.LEDGER_ANSWER_UNUSABLE,
        FinrepErrorCode.LEDGER_READ_UNAVAILABLE,
        conflict = FinrepErrorCode.LEDGER_PERIOD_NOT_ATTESTED,
    ),
    LENDING(FinrepErrorCode.LENDING_ANSWER_UNUSABLE, FinrepErrorCode.LENDING_READ_UNAVAILABLE),
    RISK_ENGINE(FinrepErrorCode.RISK_ENGINE_ANSWER_UNUSABLE, FinrepErrorCode.RISK_ENGINE_READ_UNAVAILABLE),
    ;

    @Suppress("TooGenericExceptionCaught") // every way the client can fail means there is no usable answer
    suspend fun <T : Any> read(call: suspend () -> T?): T = try {
        call()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw failureOf(e)
    } ?: throw unusable("the answer is empty")

    fun unusable(reason: String, cause: Throwable? = null): DomainException = UpstreamFailure(
        clientMessage = answerUnusable.title,
        errorCode = answerUnusable,
        internalDetail = "$name: $reason",
        cause = cause,
    )

    fun <T : Any> required(value: T?, field: String): T = value ?: throw unusable("the answer omits $field")

    /**
     * The service did answer when the REST client reports a [WebApplicationException] (an error status
     * or a malformed body), a JSON exception (a body without a required field) or a [ProcessingException]
     * at the root (a body that is not JSON at all). A lost connection has an I/O error at the root.
     */
    private fun failureOf(e: Exception): DomainException {
        val status = (e as? WebApplicationException)?.response?.status
        val causes = generateSequence<Throwable>(e) { it.cause }
        val unreadable = causes.any { it is JsonProcessingException } || causes.last() is ProcessingException
        val answered = unreadable || e is WebApplicationException
        return when {
            !answered -> Unavailable(
                clientMessage = readUnavailable.title,
                errorCode = readUnavailable,
                internalDetail = "$name gave no answer, or finrep got no token to call it with",
                cause = e,
            )
            conflict != null && status == HTTP_CONFLICT ->
                Conflict(
                    clientMessage = conflict.title,
                    errorCode = conflict,
                    internalDetail = "$name answered 409: the period is not closed, or its frozen evidence " +
                        "failed a check of that service",
                    cause = e,
                )
            else -> unusable("HTTP status ${status ?: "OK"}, or a body that cannot be read", e)
        }
    }

    private companion object {
        const val HTTP_CONFLICT = 409
    }
}

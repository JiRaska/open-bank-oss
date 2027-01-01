// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.anacredit.infrastructure.client

import com.fasterxml.jackson.core.JsonProcessingException
import com.openbank.anacredit.domain.error.AnaCreditErrorCode
import com.openbank.libs.domain.error.DomainException
import com.openbank.libs.domain.error.Unavailable
import com.openbank.libs.domain.error.UpstreamFailure
import jakarta.ws.rs.WebApplicationException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Types every failed read as the source's failure. Left alone, the source's own 403 or 404 would reach the
 * caller as if their request had been wrong. The detail goes to the log only.
 */
@Suppress("TooGenericExceptionCaught") // every way the client can fail means there is no usable answer
internal suspend fun <T : Any> readSource(source: String, call: suspend () -> T?): T = try {
    call()
} catch (e: CancellationException) {
    throw e
} catch (e: DomainException) {
    throw e
} catch (e: Exception) {
    if (hasAnswered(e)) throw unusable(source, "it refused or failed the read", e)
    throw Unavailable(
        clientMessage = AnaCreditErrorCode.SOURCE_READ_UNAVAILABLE.title,
        errorCode = AnaCreditErrorCode.SOURCE_READ_UNAVAILABLE,
        internalDetail = "$source gave no answer, or there was no token to call it with",
        cause = e,
    )
} ?: throw unusable(source, "the answer is empty")

/** An error status or an unreadable body is an answer; a timeout or a refused connection is not. */
private fun hasAnswered(failure: Throwable): Boolean =
    generateSequence(failure) { it.cause }.any { it is WebApplicationException || it is JsonProcessingException }

internal fun unusable(source: String, reason: String, cause: Throwable? = null): DomainException = UpstreamFailure(
    clientMessage = AnaCreditErrorCode.SOURCE_ANSWER_UNUSABLE.title,
    errorCode = AnaCreditErrorCode.SOURCE_ANSWER_UNUSABLE,
    internalDetail = "$source: $reason",
    cause = cause,
)

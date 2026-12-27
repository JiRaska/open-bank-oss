// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import kotlinx.coroutines.CancellationException

/**
 * Runs one upstream call and turns EVERY failure of it (refused, timeout, open circuit, error status,
 * unreadable body) into [UpstreamUnavailableException]. There is deliberately no fallback value.
 */
@Suppress("TooGenericExceptionCaught") // fail closed on whatever the transport or the client throws
internal suspend fun <T> authoritative(upstream: String, call: suspend () -> T): T = try {
    call()
} catch (e: CancellationException) {
    throw e
} catch (e: UpstreamUnavailableException) {
    throw e
} catch (e: Exception) {
    throw UpstreamUnavailableException(upstream, e)
}

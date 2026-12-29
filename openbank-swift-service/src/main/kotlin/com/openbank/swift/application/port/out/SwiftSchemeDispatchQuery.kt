// SPDX-License-Identifier: Apache-2.0

package com.openbank.swift.application.port.out

import java.time.Instant

interface SwiftSchemeDispatchQuery {
    /** Claim time of the oldest MT103 that may have reached the scheme and has no recorded answer, or null. */
    suspend fun oldestHeldAt(): Instant?
}

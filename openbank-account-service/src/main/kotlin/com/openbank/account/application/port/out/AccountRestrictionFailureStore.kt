// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

/** Durable, append-only barrier for source offsets that could not be projected. */
interface AccountRestrictionFailureStore {
    suspend fun record(topic: String, partition: Int, offset: Long)

    suspend fun hasFailures(): Boolean
}

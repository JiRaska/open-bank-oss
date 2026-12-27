// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.gdpr

import java.util.UUID

/**
 * What one service does with its data of an erased party. All of it commits or none does, and a repeated
 * call is safe: `PARTY_ERASED` is delivered at least once.
 */
fun interface PartyDataErasure {
    suspend fun erase(partyId: UUID): List<ErasureItem>
}

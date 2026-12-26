// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.application.port.out

import java.util.UUID

/**
 * Account-service's published credit standing. Null means the answer did not establish
 * whether the account may be credited — a missing field, a 404, or an unreachable account
 * service. A direct credit must not land on that uncertainty (#19363).
 */
fun interface AccountStandingPort {
    suspend fun mayCredit(accountId: UUID): Boolean?
}

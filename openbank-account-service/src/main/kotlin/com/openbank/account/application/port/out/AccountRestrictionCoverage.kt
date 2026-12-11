// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.application.port.out

import java.time.Instant

/** A current broker-verified proof that every source partition has been consumed, or null when unknown. */
interface AccountRestrictionCoverage {
    suspend fun verifiedAt(): Instant?
}

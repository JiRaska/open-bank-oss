// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.domain.model.restriction

import com.openbank.account.domain.model.AccountStanding
import com.openbank.libs.restriction.Restriction
import java.time.Instant
import java.util.UUID

/** One complete schema-v1 snapshot together with its position in the source stream. */
data class AccountRestriction(val restriction: Restriction, val watermark: Instant, val projectedAt: Instant)

data class AccountRestrictionWatermark(val watermark: Instant, val observedAt: Instant)

/**
 * Restriction-only standing for one account. A null [standing] is UNKNOWN, never unrestricted:
 * there is no fresh watermark proving absence. Known restrictions still fail closed while stale.
 */
data class AccountRestrictionStanding(
    val standing: AccountStanding?,
    val activeRestrictionIds: Set<UUID>,
    val watermark: Instant?,
    val fresh: Boolean,
)

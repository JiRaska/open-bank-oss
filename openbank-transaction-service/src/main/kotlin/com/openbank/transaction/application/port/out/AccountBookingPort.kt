// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.transaction.application.port.out

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.market.BookingContext
import java.util.UUID

interface AccountBookingPort {
    suspend fun context(accountId: UUID, synthetic: Boolean, currency: CurrencyCode): BookingContext?

    /**
     * Refuses a credit when account-service says the target may not be credited (#19363).
     * A missing or unreadable standing is unavailable, not a permanent refusal.
     */
    suspend fun requireTargetCreditable(accountId: UUID, synthetic: Boolean)

    /**
     * Refuses a branch refund only when standing was read and says the account may not be credited.
     * An unreadable standing does not block the committed branch route (#19363).
     */
    suspend fun refuseKnownUncreditableTarget(accountId: UUID, synthetic: Boolean)
}

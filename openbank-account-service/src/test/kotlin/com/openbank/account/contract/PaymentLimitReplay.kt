// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.contract

import io.quarkus.security.runtime.QuarkusSecurityIdentity

/** Shared by folder and broker replay. Only these payment-limit calls use a rail's test identity. */
object PaymentLimitReplay {
    private const val DOMESTIC = "openbank-domestic-payment"
    const val DOMESTIC_OWNER = "service-account-$DOMESTIC"

    private val calls = mapOf(
        DOMESTIC to setOf(
            "POST a reservation of a domestic payment's part of the account's limits",
            "POST a reservation of a domestic payment over the per-payment limit",
            "POST a confirm of a domestic payment's limit reservation",
            "POST a release of a domestic payment's limit reservation",
            "POST a release for a domestic payment that reserved nothing",
        ),
        "openbank-sepa-instant" to setOf("POST a SEPA Instant payment limit reservation in EUR on a CZK account"),
        "openbank-sepa-payment" to setOf("POST a SEPA payment limit reservation in EUR on a CZK account"),
    )

    fun identity(consumer: String, description: String): QuarkusSecurityIdentity? =
        if (description in calls[consumer].orEmpty()) CustomerEdgeProtectionReplay.serviceIdentity(consumer) else null
}

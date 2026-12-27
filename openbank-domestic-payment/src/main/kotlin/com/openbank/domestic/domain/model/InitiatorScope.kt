// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.domain.model

import java.util.UUID

/**
 * Which debtor accounts an authenticated initiator may pay FROM (ADR-0335 D5). Decided before
 * anything is persisted, so a refused instruction leaves no row and consumes no idempotency key.
 */
sealed interface InitiatorScope {
    fun permits(debtorAccountId: UUID): Boolean

    /** Third-party payments have their own key namespace, which nobody else may claim (#15016). */
    fun permitsKey(idempotencyKey: String): Boolean = !idempotencyKey.trim().startsWith(ThirdParty.KEY_PREFIX)

    /** Staff and the customer edge (which carries its own ownership checks): unchanged behaviour. */
    data object General : InitiatorScope {
        override fun permits(debtorAccountId: UUID): Boolean = true
    }

    /**
     * A declared scoped initiator (rules.yaml `scoped_payment_initiators`): only from its one
     * configured debtor account. An unconfigured account (null) permits nothing — fail closed.
     */
    data class Scoped(val principal: String, val debtorAccountId: UUID?) : InitiatorScope {
        override fun permits(debtorAccountId: UUID): Boolean =
            this.debtorAccountId != null && this.debtorAccountId == debtorAccountId
    }

    /**
     * psd2-service, paying for a PSU who approved this payment at a third party (#15016). Any debtor
     * account, because the PSU's consent and SCA decide that upstream, but only under keys
     * `psd2-payment:<uuid>`. The key marks the payment as its own, and it may read back no other.
     */
    data object ThirdParty : InitiatorScope {
        const val KEY_PREFIX = "psd2-payment:"
        private val KEY = Regex("^psd2-payment:[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")

        override fun permits(debtorAccountId: UUID): Boolean = true

        override fun permitsKey(idempotencyKey: String): Boolean = KEY.matches(idempotencyKey)
    }

    /** A machine with no staff role and no declaration: may initiate nothing. */
    data object Undeclared : InitiatorScope {
        override fun permits(debtorAccountId: UUID): Boolean = false
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.contract

import com.openbank.libs.authz.ServiceAccountIdentity
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class PaymentLimitReplayTest {
    @Test
    fun `only the rail that made the reservation owns the settlement fixture`() {
        val confirm = "POST a confirm of a domestic payment's limit reservation"
        val owner = PaymentLimitReplay.identity("openbank-domestic-payment", confirm)
        assertThat(ServiceAccountIdentity.verifiedPrincipalName(owner)).isEqualTo(PaymentLimitReplay.DOMESTIC_OWNER)
        assertThat(PaymentLimitReplay.identity("openbank-sepa-payment", confirm)).isNull()
        assertThat(PaymentLimitReplay.identity("openbank-sepa-instant", confirm)).isNull()
        assertThat(PaymentLimitReplay.identity("openbank-domestic-payment", "GET the debtor account")).isNull()
    }

    @Test
    fun `the SEPA consumer's 401 interaction must stay anonymous`() {
        val refused = "POST a SEPA payment limit reservation with no M2M identity is refused"
        assertThat(PaymentLimitReplay.identity("openbank-sepa-payment", refused)).isNull()
    }

    @Test
    fun `the domestic consumer's 401 interaction must stay anonymous`() {
        val refused = "GET the debtor account with its standing with no M2M identity is refused"
        val reservationRefused = "POST a domestic payment limit reservation with no M2M identity is refused"
        assertThat(PaymentLimitReplay.identity("openbank-domestic-payment", refused)).isNull()
        assertThat(PaymentLimitReplay.identity("openbank-domestic-payment", reservationRefused)).isNull()
        assertThat(PaymentLimitReplay.identity("", "POST a confirm of a domestic payment's limit reservation")).isNull()
    }

    @Test
    fun `the SEPA Instant consumer's 401 interaction must stay anonymous`() {
        val refused = "POST a SEPA Instant payment limit reservation with no M2M identity is refused"
        assertThat(PaymentLimitReplay.identity("openbank-sepa-instant", refused)).isNull()
    }

    @Test
    fun `each euro rail replays only its own currency refusal`() {
        val instant = "POST a SEPA Instant payment limit reservation in EUR on a CZK account"
        val regular = "POST a SEPA payment limit reservation in EUR on a CZK account"
        val instantOwner = PaymentLimitReplay.identity("openbank-sepa-instant", instant)
        val regularOwner = PaymentLimitReplay.identity("openbank-sepa-payment", regular)
        assertThat(ServiceAccountIdentity.verifiedClientId(instantOwner)).isEqualTo("openbank-sepa-instant")
        assertThat(ServiceAccountIdentity.verifiedClientId(regularOwner)).isEqualTo("openbank-sepa-payment")
        assertThat(PaymentLimitReplay.identity("openbank-sepa-payment", instant)).isNull()
        assertThat(PaymentLimitReplay.identity("openbank-sepa-instant", regular)).isNull()
    }
}

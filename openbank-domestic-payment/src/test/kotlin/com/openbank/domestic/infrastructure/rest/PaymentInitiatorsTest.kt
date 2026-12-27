// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.rest

import com.openbank.domestic.domain.model.PaymentInitiator
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.security.Principal

class PaymentInitiatorsTest {
    private fun identity(caller: Principal) = mockk<SecurityIdentity> {
        every { principal } returns caller
    }

    private fun token(personId: Any?) = mockk<JsonWebToken> {
        every { name } returns "operator-1"
        every { getClaim<Any?>("person_id") } returns personId
        every { getClaim<Any?>("amr") } returns null
    }

    @Test
    fun `the token names the account and its person`() {
        assertThat(identity(token("person-1")).initiator()).isEqualTo(PaymentInitiator("operator-1", "person-1"))
    }

    @Test
    fun `a token with no person or with two names none`() {
        assertThat(identity(token(null)).initiator()).isEqualTo(PaymentInitiator("operator-1", null))
        assertThat(identity(token(listOf("person-1", "person-2"))).initiator())
            .isEqualTo(PaymentInitiator("operator-1", null))
    }

    @Test
    fun `an identity without a token has no person`() {
        assertThat(identity(Principal { "service-account-x" }).initiator())
            .isEqualTo(PaymentInitiator("service-account-x", null))
    }
}

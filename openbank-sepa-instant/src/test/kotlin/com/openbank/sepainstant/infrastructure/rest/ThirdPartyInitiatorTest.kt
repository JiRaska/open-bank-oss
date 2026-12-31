// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.rest

import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import jakarta.ws.rs.ForbiddenException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.util.UUID

class ThirdPartyInitiatorTest {

    private val key = "psd2-payment:${UUID.randomUUID()}"
    private val psd2 = machine("service-account-openbank-psd2", azp = "openbank-psd2")

    /** The right name on another client's token is not the caller. */
    private val lookalike = machine("service-account-openbank-psd2", azp = "openbank-services")
    private val other = machine("service-account-openbank-standing-order", azp = "openbank-standing-order")

    private fun machine(name: String, azp: String): SecurityIdentity {
        val jwt = mockk<JsonWebToken>(relaxed = true)
        every { jwt.name } returns name
        every { jwt.subject } returns "synthetic-subject"
        every { jwt.getClaim<Any?>("azp") } returns azp
        every { jwt.getClaim<Any?>("preferred_username") } returns name
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
    }

    @Test
    fun `only the verified psd2 client is the third-party initiator`() {
        assertThat(ThirdPartyInitiator.isCaller(psd2)).isTrue()
        assertThat(ThirdPartyInitiator.isCaller(lookalike)).isFalse()
        assertThat(ThirdPartyInitiator.isCaller(other)).isFalse()
    }

    @Test
    fun `the key namespace belongs to psd2, and psd2 to the namespace`() {
        assertThatCode { ThirdPartyInitiator.requireOwnKey(psd2, key) }.doesNotThrowAnyException()
        assertThatCode { ThirdPartyInitiator.requireOwnKey(other, "k-1") }.doesNotThrowAnyException()
        listOf("k-1", "psd2-payment:", "psd2-payment:x", "$key ", "x$key").forEach {
            assertThatThrownBy { ThirdPartyInitiator.requireOwnKey(psd2, it) }
                .describedAs(it).isInstanceOf(ForbiddenException::class.java)
        }
        listOf(key, " $key", "psd2-payment:x").forEach {
            assertThatThrownBy { ThirdPartyInitiator.requireOwnKey(other, it) }
                .describedAs(it).isInstanceOf(ForbiddenException::class.java)
        }
    }

    @Test
    fun `ROLE_API alone opens nothing for another machine`() {
        val staff = listOf("ROLE_OPERATOR")
        assertThatCode { ThirdPartyInitiator.requireStaffRoleOrCaller(psd2, staff) }.doesNotThrowAnyException()
        assertThatThrownBy { ThirdPartyInitiator.requireStaffRoleOrCaller(other, staff) }
            .isInstanceOf(ForbiddenException::class.java)
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.authz

import io.mockk.every
import io.mockk.mockk
import jakarta.json.Json
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.security.Principal

/** ADR-0399: the token claims rest.rego's step-up rule reads, and their fail-closed absence. */
class StepUpTokenAttributesTest {

    private fun jwt(acr: Any?, authTime: Any?) = mockk<JsonWebToken> {
        every { getClaim<Any?>("acr") } returns acr
        every { getClaim<Any?>("auth_time") } returns authTime
    }

    @Test
    fun `acr and auth_time are forwarded`() {
        assertThat(stepUpTokenAttributes(jwt("passkey-stepup", 1_700_000_000L)))
            .isEqualTo(mapOf("token_acr" to "passkey-stepup", "token_auth_time" to 1_700_000_000L))
    }

    @Test
    fun `json-typed claims are unwrapped`() {
        val acr = Json.createValue("passkey-stepup")
        val authTime = Json.createValue(1_700_000_000L)
        assertThat(stepUpTokenAttributes(jwt(acr, authTime)))
            .isEqualTo(mapOf("token_acr" to "passkey-stepup", "token_auth_time" to 1_700_000_000L))
    }

    @Test
    fun `absent claims are omitted, never defaulted`() {
        assertThat(stepUpTokenAttributes(jwt(null, null))).isEmpty()
    }

    @Test
    fun `an unreadable claim is omitted`() {
        val token = mockk<JsonWebToken> {
            every { getClaim<Any?>("acr") } throws IllegalStateException("boom")
            every { getClaim<Any?>("auth_time") } returns "not-a-number"
        }
        assertThat(stepUpTokenAttributes(token)).isEmpty()
    }

    @Test
    fun `a non-JWT principal contributes nothing`() {
        assertThat(stepUpTokenAttributes(Principal { "user" })).isEmpty()
        assertThat(stepUpTokenAttributes(null)).isEmpty()
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.application.port.`in`.DelegationLifecycleApprovalUseCase
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.security.Principal
import java.util.UUID

class DelegationLifecycleApprovalResourceTest {
    private val commands: DelegationLifecycleApprovalUseCase = mockk()
    private val operator = Principal { "checker" }

    private fun resource(enabled: Boolean) =
        DelegationLifecycleApprovalResource(commands, mockk(), enabled).apply {
            identity = mockk {
                every { principal } returns operator
            }
        }

    @Test
    fun `emergency stop leaves capabilities readable and stops both writes`() {
        val resource = resource(false)
        assertThat(resource.capabilities().mutationsEnabled).isFalse()
        assertThatThrownBy { runBlocking { resource.propose(null, null) } }
            .isInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { runBlocking { resource.decide(UUID.randomUUID(), null) } }
            .isInstanceOf(NotFoundException::class.java)
    }

    @Test
    fun `a bare operator name may read but cannot propose or decide`() {
        val resource = resource(true)
        assertThat(resource.capabilities().mutationsEnabled).isTrue()
        assertThatThrownBy { runBlocking { resource.propose(null, null) } }
            .isInstanceOf(ForbiddenException::class.java)
        assertThatThrownBy { runBlocking { resource.decide(UUID.randomUUID(), null) } }
            .isInstanceOf(ForbiddenException::class.java)
    }
}

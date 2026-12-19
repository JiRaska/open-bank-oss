// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.transaction.application.port.`in`.TransactionUseCase
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.SecurityContext
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.Config
import org.junit.jupiter.api.Test
import java.util.Optional

class SyntheticTransferOptInTest {
    @Test
    fun `endpoint denies trusted taint when opt-in is missing disabled or unreadable`() {
        val transactions = mockk<TransactionUseCase>()
        val security = mockk<SecurityContext>()
        val requestContext = mockk<ContainerRequestContext>()
        val config = mockk<Config>()
        val resource = TransactionResource(transactions, mockk(), mockk(), mockk(), mockk()).apply {
            relayConfig = config
            taintContext = SyntheticTaintContext().apply { tainted = true }
        }

        for (configured in listOf(Optional.empty<Boolean>(), Optional.of(false))) {
            every { config.getOptionalValue(RELAY_ENABLED, Boolean::class.javaObjectType) } returns configured
            assertDenied(resource, security, requestContext)
        }

        every { config.getOptionalValue(RELAY_ENABLED, Boolean::class.javaObjectType) } throws
            IllegalArgumentException("unreadable opt-in")
        assertDenied(resource, security, requestContext)
        verify { listOf(transactions, security, requestContext) wasNot Called }
    }

    private fun assertDenied(
        resource: TransactionResource,
        security: SecurityContext,
        requestContext: ContainerRequestContext,
    ) {
        assertThatThrownBy { runBlocking { resource.initiateSyntheticTransfer(null, null, security, requestContext) } }
            .isInstanceOf(ForbiddenException::class.java)
            .hasMessage("Synthetic transfer relay is disabled")
    }

    private companion object {
        const val RELAY_ENABLED = "openbank.synthetic-transfer.relay-enabled"
    }
}

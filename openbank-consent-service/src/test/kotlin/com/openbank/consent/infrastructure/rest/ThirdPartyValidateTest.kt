// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.infrastructure.rest

import com.openbank.consent.application.port.`in`.ValidateConsentCommand
import com.openbank.consent.application.port.`in`.ValidateConsentUseCase
import com.openbank.consent.domain.model.ConsentScope
import com.openbank.consent.domain.model.GranteeType
import com.openbank.consent.infrastructure.rest.dto.ValidateConsentRequest
import com.openbank.consent.infrastructure.security.ThirdPartyConsentScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class ThirdPartyValidateTest {

    @Test
    fun `validate asks only about the grantee type the caller may see`() {
        listOf(GranteeType.TPP, null).forEach { visible ->
            assertThat(commandFor(visible).onlyGranteeType).isEqualTo(visible)
        }
    }

    private fun commandFor(visible: GranteeType?): ValidateConsentCommand {
        val command = slot<ValidateConsentCommand>()
        val validate = mockk<ValidateConsentUseCase>()
        coEvery { validate.validateConsent(capture(command)) } throws Answered()
        val scope = mockk<ThirdPartyConsentScope>(relaxUnitFun = true)
        every { scope.visibleGranteeType() } returns visible
        val resource = ConsentResource(mockk(), mockk(), mockk(), validate, mockk(), mockk(), mockk(), scope)
        val request = ValidateConsentRequest("tpp-1", ConsentScope.ACCOUNTS_READ, null)
        runCatching { runBlocking { resource.validate(UUID.randomUUID(), request) } }
        return command.captured
    }

    private class Answered : RuntimeException()
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.consent.infrastructure.rest

import com.openbank.consent.application.port.`in`.RevokeConsentUseCase
import com.openbank.consent.infrastructure.rest.dto.RevokeConsentRequest
import com.openbank.consent.infrastructure.security.ThirdPartyConsentScope
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class ThirdPartyRevokeTest {

    @Test
    fun `psd2-service must name the third party whose consent it revokes`() {
        val revoke = mockk<RevokeConsentUseCase>()
        val scope = mockk<ThirdPartyConsentScope>(relaxUnitFun = true)
        every { scope.applies() } returns true
        val resource = ConsentResource(mockk(), revoke, mockk(), mockk(), mockk(), mockk(), mockk(), scope)

        assertThrows<IllegalArgumentException> {
            runBlocking { resource.revoke(UUID.randomUUID(), UUID.randomUUID(), null, RevokeConsentRequest("test")) }
        }

        coVerify(exactly = 0) { revoke.revokeConsent(any()) }
    }
}

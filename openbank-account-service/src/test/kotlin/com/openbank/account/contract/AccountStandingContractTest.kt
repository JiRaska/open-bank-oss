// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.account.contract

import com.openbank.account.domain.model.StandingReason
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class AccountStandingContractTest {

    @Test
    fun `account standing publishes every domain reason including restrictions`() {
        val openApi = File("src/main/resources/openapi.yaml").readText()
        val enumLine = openApi.lineSequence().single { it.trim().startsWith("enum: [ACCOUNT_PENDING_ACTIVATION,") }
        val published = enumLine.substringAfter('[').substringBefore(']').split(',').map { it.trim() }

        assertThat(published).containsExactlyInAnyOrderElementsOf(StandingReason.entries.map(Enum<*>::name))
    }
}

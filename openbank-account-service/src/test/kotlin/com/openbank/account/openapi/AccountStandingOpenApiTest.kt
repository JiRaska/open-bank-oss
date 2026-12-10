// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.account.openapi

import com.openbank.account.domain.model.StandingReason
import com.openbank.account.infrastructure.rest.dto.AccountRestrictionReason
import com.openbank.account.infrastructure.rest.dto.AccountStandingReason
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class AccountStandingOpenApiTest {

    @Test
    fun `account standing keeps legacy reasons and publishes restriction reasons separately`() {
        val openApi = File("src/main/resources/openapi.yaml").readText()
        val legacyLine = openApi.lineSequence().single { it.trim().startsWith("enum: [ACCOUNT_PENDING_ACTIVATION,") }
        val restrictionLine = openApi.lineSequence().single { it.trim().startsWith("enum: [ACCOUNT_RESTRICTED,") }
        val legacy = legacyLine.substringAfter('[').substringBefore(']').split(',').map { it.trim() }
        val restrictions = restrictionLine.substringAfter('[').substringBefore(']').split(',').map { it.trim() }

        val legacyReasons = AccountStandingReason.entries.map(Enum<*>::name)
        val restrictionReasons = AccountRestrictionReason.entries.map(Enum<*>::name)
        assertThat(legacy).containsExactlyInAnyOrderElementsOf(legacyReasons)
        assertThat(restrictions).containsExactlyInAnyOrderElementsOf(restrictionReasons)
        assertThat(StandingReason.entries.map(Enum<*>::name)).containsExactlyInAnyOrderElementsOf(
            legacyReasons + AccountRestrictionReason.ACCOUNT_RESTRICTED.name,
        )
    }
}

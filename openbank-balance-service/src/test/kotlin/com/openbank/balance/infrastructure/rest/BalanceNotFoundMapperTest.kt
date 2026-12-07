// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.balance.infrastructure.rest

import com.openbank.balance.application.usecase.BalanceNotFoundException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** statement-service matches this exact code as "no balance row yet" (#17802); it is a contract. */
class BalanceNotFoundMapperTest {
    @Test
    fun `a missing balance row answers 404 with the stable BALANCE_ROW_ABSENT code`() {
        val r = BalanceNotFoundMapper().toResponse(BalanceNotFoundException("Balance not found"))
        assertThat(r.status).isEqualTo(404)
        @Suppress("UNCHECKED_CAST")
        val body = r.entity as Map<String, Any?>
        assertThat(body["code"]).isEqualTo("BALANCE_ROW_ABSENT")
        assertThat(body["error"]).isEqualTo("NOT_FOUND")
    }
}

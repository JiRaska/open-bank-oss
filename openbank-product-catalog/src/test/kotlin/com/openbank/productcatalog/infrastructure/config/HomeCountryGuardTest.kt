// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.config

import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class HomeCountryGuardTest {
    @Test
    fun `accepts an ISO 3166-1 alpha-2 home country`() {
        assertThatCode { HomeCountryGuard("CZ") }.doesNotThrowAnyException()
        assertThatCode { HomeCountryGuard("DE") }.doesNotThrowAnyException()
    }

    @Test
    fun `refuses to construct for anything but two uppercase letters`() {
        listOf("", "cz", "Cz", "CZE", "C", "C1", " CZ", "CZ ").forEach { value ->
            assertThatThrownBy { HomeCountryGuard(value) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("openbank.catalog.home-country must be an ISO 3166-1 alpha-2 code")
        }
    }
}

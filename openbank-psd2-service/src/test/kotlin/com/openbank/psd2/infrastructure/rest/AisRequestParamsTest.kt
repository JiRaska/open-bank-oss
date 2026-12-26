// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.rest

import com.openbank.psd2.application.usecase.Psd2RequestFormatException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class AisRequestParamsTest {

    @Test
    fun `a literal address means the PSU is present, no header means absent`() {
        assertThat(AisRequestParams.psuPresent(null)).isFalse()
        listOf("192.0.2.10", "2001:db8::1", "::ffff:192.0.2.10", "2001:0db8:0000:0000:0000:0000:0000:0001")
            .forEach { assertThat(AisRequestParams.psuPresent(it)).describedAs(it).isTrue() }
    }

    @Test
    fun `anything else is a format error, never an exemption`() {
        listOf(
            "", " ", "x", "true", "1", "127.1", "256.0.0.1", "192.0.2.010", "192.0.2.10 ", "192.0.2.10,192.0.2.11",
            "localhost", "example.org", ":", "1:2", "2001:db8::1%eth0", "[2001:db8::1]", "192.0.2.10:443", "beef",
        ).forEach {
            assertThatThrownBy { AisRequestParams.psuPresent(it) }
                .describedAs(it).isInstanceOf(Psd2RequestFormatException::class.java)
        }
    }
}

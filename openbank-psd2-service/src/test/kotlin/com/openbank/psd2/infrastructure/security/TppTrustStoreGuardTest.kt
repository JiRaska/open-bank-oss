// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.security

import io.mockk.every
import io.mockk.mockk
import io.quarkus.tls.TlsConfiguration
import io.quarkus.tls.TlsConfigurationRegistry
import io.vertx.core.net.KeyCertOptions
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Optional

class TppTrustStoreGuardTest {

    @Test
    fun `a listener certificate without a trust store stops the start`() {
        assertThatThrownBy { guard(certificate = "/tls.crt") }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { guard(keyStore = "/tls.p12") }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a named TLS configuration stops the start`() {
        assertThatThrownBy { guard(certificate = "/tls.crt", trustFile = "/ca.crt", named = "other") }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a default TLS configuration with a key store stops the start`() {
        val default = tlsConfiguration(mockk<KeyCertOptions>())

        assertThatThrownBy { guard(default = default) }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { guard(certificate = "/tls.crt", trustFile = "/ca.crt", default = default) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a default TLS configuration without a key store is no listener`() {
        assertThatCode { guard(default = tlsConfiguration(null)) }.doesNotThrowAnyException()
    }

    @Test
    fun `a listener with its own trust store starts, and so does a service without TLS`() {
        assertThatCode {
            guard(certificate = "/tls.crt", trustFile = "/ca.crt")
            guard(keyStore = "/tls.p12", trustStore = "/ca.p12")
            guard()
        }.doesNotThrowAnyException()
    }

    private fun tlsConfiguration(keyStore: KeyCertOptions?) =
        mockk<TlsConfiguration> { every { keyStoreOptions } returns keyStore }

    private fun guard(
        certificate: String? = null,
        keyStore: String? = null,
        trustFile: String? = null,
        trustStore: String? = null,
        named: String? = null,
        default: TlsConfiguration? = null,
    ) = TppTrustStoreGuard(
        certificates = Optional.ofNullable(certificate?.let(::listOf)),
        keyStore = Optional.ofNullable(keyStore),
        trustFiles = Optional.ofNullable(trustFile?.let(::listOf)),
        trustStore = Optional.ofNullable(trustStore),
        namedConfiguration = Optional.ofNullable(named),
        registry = mockk { every { getDefault() } returns Optional.ofNullable(default) },
    )
}

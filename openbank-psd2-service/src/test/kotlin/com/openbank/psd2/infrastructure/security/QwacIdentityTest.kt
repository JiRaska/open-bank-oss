// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.security

import com.openbank.psd2.integration.TppCertificates
import io.mockk.every
import io.mockk.mockk
import io.vertx.core.http.HttpServerRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import javax.net.ssl.SSLPeerUnverifiedException

class QwacIdentityTest {

    @TempDir
    lateinit var directory: Path

    private fun certificate(subject: String) =
        TppCertificates.generate(directory.resolve("${UUID.randomUUID()}.p12"), subject, "throwaway-password")

    @Test
    fun `the PSD2 organizationIdentifier names the TPP`() {
        assertThat(QwacIdentity.of(certificate("CN=x, OID.2.5.4.97=PSDCZ-CNB-12345678, O=Synthetic, C=CZ")))
            .isEqualTo("PSDCZ-CNB-12345678")
    }

    @Test
    fun `a subject without exactly one PSD2 identifier names nobody`() {
        listOf(
            "CN=x, O=Synthetic, C=CZ",
            // The identifier in another attribute is just text its holder chose.
            "CN=PSDCZ-CNB-12345678, C=CZ",
            "CN=\"x, OID.2.5.4.97=PSDCZ-CNB-12345678\", C=CZ",
            "CN=x, OID.2.5.4.97=VATCZ-12345678, C=CZ",
            "CN=x, OID.2.5.4.97=PSDCZ-CNB-1, OID.2.5.4.97=PSDCZ-CNB-2, C=CZ",
        ).forEach { assertThat(QwacIdentity.of(certificate(it))).describedAs(it).isNull() }
    }

    @Test
    fun `the PSU is shown the certificate's organisation, or nothing`() {
        assertThat(QwacIdentity.nameOf(certificate("CN=x, OID.2.5.4.97=PSDCZ-CNB-1, O=Synthetic Pay, C=CZ")))
            .isEqualTo("Synthetic Pay")
        // The last one holds a right-to-left override, written as its code point.
        val reversed = "Synthetic${Char(0x202E)}yaP"
        val tooLong = "n".repeat(141)
        listOf("CN=Your Bank, C=CZ", "CN=x, O=One, O=Two, C=CZ", "CN=x, O=$tooLong, C=CZ", "CN=x, O=$reversed")
            .forEach { assertThat(QwacIdentity.nameOf(certificate(it))).describedAs(it).isNull() }
    }

    @Test
    fun `no TLS or no client certificate names nobody`() {
        val plain = mockk<HttpServerRequest>()
        every { plain.isSSL } returns false
        assertThat(QwacIdentity.of(plain)).isNull()

        val anonymous = mockk<HttpServerRequest>()
        every { anonymous.isSSL } returns true
        every { anonymous.connection().peerCertificates() } throws SSLPeerUnverifiedException("none")
        assertThat(QwacIdentity.of(anonymous)).isNull()
    }
}

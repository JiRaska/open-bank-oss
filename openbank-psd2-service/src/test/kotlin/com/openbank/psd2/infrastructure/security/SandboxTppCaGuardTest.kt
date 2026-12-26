// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.infrastructure.security

import com.openbank.psd2.integration.TppCertificates
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.Optional

class SandboxTppCaGuardTest {

    @TempDir
    lateinit var dir: Path

    @Test
    fun `the sandbox CA stops the service unless it is allowed`() {
        val trust = trustStore("sandbox", sandboxCaName())

        assertThatThrownBy { SandboxTppCaGuard(Optional.of(listOf(trust)), allowed = false) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatCode { SandboxTppCaGuard(Optional.of(listOf(trust)), allowed = true) }.doesNotThrowAnyException()
    }

    @Test
    fun `it is found among other issuers too`() {
        val both = dir.resolve("both.pem")
        val stores = listOf(trustStore("other", "Some QTSP"), trustStore("sandbox", sandboxCaName()))
        Files.writeString(both, stores.joinToString("") { Files.readString(Path.of(it)) })

        assertThatThrownBy { SandboxTppCaGuard(Optional.of(listOf("$both")), allowed = false) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `another issuer, or none, needs no permission`() {
        val trust = trustStore("other", "Some QTSP")

        assertThatCode { SandboxTppCaGuard(Optional.of(listOf(trust)), allowed = false) }.doesNotThrowAnyException()
        assertThatCode { SandboxTppCaGuard(Optional.empty(), allowed = false) }.doesNotThrowAnyException()
    }

    /** Read from the deployed manifest, so renaming the CA there cannot switch the guard off unnoticed. */
    private fun sandboxCaName(): String {
        val manifest = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("openbank-infra/gitops/components/psd2-service/psd2-tls.yaml") }
            .first(Files::exists)
        return Regex("commonName: (.+)").find(Files.readString(manifest))!!.groupValues[1].also {
            assertThat(it).contains("Sandbox")
        }
    }

    private fun trustStore(file: String, name: String): String {
        val certificate = TppCertificates.generate(
            dir.resolve("$file.p12"),
            "CN=\"$name\"",
            "sandbox-guard-test",
        )
        val body = Base64.getMimeEncoder().encodeToString(certificate.encoded)
        val pem = "-----BEGIN CERTIFICATE-----\n$body\n-----END CERTIFICATE-----\n"
        return Files.writeString(dir.resolve("$file.pem"), pem).toString()
    }
}

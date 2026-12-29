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

        assertThatThrownBy { guard(listOf(trust)) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatCode { guard(listOf(trust), allowed = true) }.doesNotThrowAnyException()
    }

    @Test
    fun `it is found among other issuers too`() {
        val both = dir.resolve("both.pem")
        val stores = listOf(trustStore("other", "Some QTSP"), trustStore("sandbox", sandboxCaName()))
        Files.writeString(both, stores.joinToString("") { Files.readString(Path.of(it)) })

        assertThatThrownBy { guard(listOf("$both")) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `another issuer, or none, needs no permission`() {
        val trust = trustStore("other", "Some QTSP")

        assertThatCode { guard(listOf(trust)) }.doesNotThrowAnyException()
        assertThatCode { guard() }.doesNotThrowAnyException()
    }

    @Test
    fun `it is found in a single trust store file too`() {
        val trust = trustStore("sandbox", sandboxCaName())

        assertThatThrownBy { guard(single = trust) }.isInstanceOf(IllegalStateException::class.java)
        assertThatCode { guard(single = trust, allowed = true) }.doesNotThrowAnyException()
    }

    @Test
    fun `a store that cannot be checked stops the service, allowed or not`() {
        val empty = Files.writeString(dir.resolve("empty.pem"), "").toString()
        trustStore("sandbox", sandboxCaName())
        val keyStore = dir.resolve("sandbox.p12").toString()

        listOf(empty, keyStore, dir.resolve("missing.pem").toString()).forEach { store ->
            assertThatThrownBy { guard(listOf(store), allowed = true) }.describedAs(store)
                .isInstanceOf(Exception::class.java)
        }
    }

    private fun guard(stores: List<String>? = null, single: String? = null, allowed: Boolean = false) =
        SandboxTppCaGuard(Optional.ofNullable(stores), Optional.ofNullable(single), allowed)

    /** Read from the deployed manifest, so this test notices a CA renamed there whenever it runs. */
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

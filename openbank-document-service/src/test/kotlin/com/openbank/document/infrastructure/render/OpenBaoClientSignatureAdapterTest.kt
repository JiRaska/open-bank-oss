// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.render

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * No real OpenBao is available in this test (or in local dev) — a nonexistent ServiceAccount
 * token path is exactly the signal [OpenBaoClientSignatureAdapter] uses to take its DEV-ONLY
 * ephemeral fallback, so this test exercises that path (the real-OpenBao path is verified live in
 * the sandbox, ADR-0162 D4 continued / runbook 0008).
 */
class OpenBaoClientSignatureAdapterTest {

    private fun adapter(requireTrustedIssuer: Boolean = false, saTokenPath: String = MISSING_TOKEN_PATH) =
        OpenBaoClientSignatureAdapter(
            baoAddr = "https://openbao.invalid:8203",
            baoCaFile = java.util.Optional.empty(),
            role = "document-service-signing",
            issuePath = "pki-document-signing/issue/client-signing",
            saTokenPath = saTokenPath,
            ttl = "300s",
            requireTrustedIssuer = requireTrustedIssuer,
            objectMapper = ObjectMapper(),
            partyLookupPort = mockk(relaxed = true),
            clock = Clock.fixed(Instant.parse("2026-07-20T10:00:00Z"), ZoneOffset.UTC),
        )

    @Test
    fun `falls back to a valid ephemeral one-time signature when OpenBao is not reachable`(): Unit = runBlocking {
        // The fallback must be taken for the reason this test sets up (no projected token at the
        // configured path), not for an unrelated failure further along the call.
        assertThat(Path.of(MISSING_TOKEN_PATH)).doesNotExist()
        val pdf = blankPdf()

        val signed = adapter().signAsClient(pdf, "party-42")

        val signatures = Loader.loadPDF(signed).use { it.signatureDictionaries }
        assertThat(signatures).hasSize(1)
        assertThat(signatures[0].name).isEqualTo("party-42")
    }

    @Test
    fun `fails loud instead of falling back when require-trusted-issuer is set`(): Unit = runBlocking {
        // Fail-closed go-live gate: with no real OpenBao reachable and the guard on, a signing act
        // must refuse rather than silently produce an evidence-worthless ephemeral signature.
        assertThatThrownBy { runBlocking { adapter(requireTrustedIssuer = true).signAsClient(blankPdf(), "party-42") } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("require-trusted-issuer")
            .hasMessageContaining("no projected ServiceAccount token")
    }

    @Test
    fun `with a token present the refusal names the OpenBao call failure, not the token path`(
        @TempDir dir: Path,
    ): Unit = runBlocking {
        // Control for the case above: the reason in the message tracks the actual failure, so the
        // "no projected ServiceAccount token" assertion there cannot pass by accident.
        val token = Files.writeString(dir.resolve("token"), "not-a-real-jwt")
        assertThatThrownBy {
            runBlocking {
                adapter(requireTrustedIssuer = true, saTokenPath = token.toString())
                    .signAsClient(blankPdf(), "party-42")
            }
        }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("require-trusted-issuer")
            .hasMessageNotContaining("no projected ServiceAccount token")
    }

    @Test
    fun `re-signing for the same party is idempotent — no second signature is layered`(): Unit = runBlocking {
        val once = adapter().signAsClient(blankPdf(), "party-42")
        val twice = adapter().signAsClient(once, "party-42")

        val signatures = Loader.loadPDF(twice).use { it.signatureDictionaries }
        assertThat(signatures).hasSize(1)
        assertThat(signatures[0].name).isEqualTo("party-42")
    }

    private companion object {
        const val MISSING_TOKEN_PATH = "/nonexistent/path/token"
    }

    private fun blankPdf(): ByteArray {
        PDDocument().use { document ->
            document.addPage(PDPage())
            val output = ByteArrayOutputStream()
            document.save(output)
            return output.toByteArray()
        }
    }
}

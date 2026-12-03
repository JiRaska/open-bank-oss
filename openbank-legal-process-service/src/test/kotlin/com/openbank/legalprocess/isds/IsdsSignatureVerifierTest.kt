// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.legalprocess.TestPki
import org.bouncycastle.cms.CMSSignedData
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit

class IsdsSignatureVerifierTest {
    private val pki = TestPki.shared
    private val verifier = IsdsSignatureVerifier(listOf(pki.ca))
    private val content = TestPki.envelope("501")

    // Negative cases first: each would pass against a parse-only implementation.

    @Test
    fun `a payload altered after signing is rejected`() {
        val signed = pki.sign(content)
        val marker = "Zku".toByteArray()
        val at = indexOf(signed, marker)
        check(at >= 0) { "fixture must contain the attached content" }
        val tampered = signed.copyOf().also { it[at] = 'X'.code.toByte() }

        val result = verifier.verify(tampered)

        assertFalse(result.verified)
        assertEquals(SignatureReason.SIGNATURE_INVALID, result.reason)
        assertNull(result.content, "unverified content must never be handed to a parser")
    }

    @Test
    fun `a valid signature from a certificate outside the trust anchors is untrusted`() {
        val result = verifier.verify(pki.sign(content, trusted = false))
        assertFalse(result.verified)
        assertEquals(SignatureReason.CHAIN_UNTRUSTED, result.reason)
    }

    @Test
    fun `no configured trust anchors fails closed`() {
        val result = IsdsSignatureVerifier(emptyList()).verify(pki.sign(content))
        assertEquals(SignatureReason.NO_TRUST_ANCHORS, result.reason)
    }

    @Test
    fun `bytes that are not CMS are rejected`() {
        assertEquals(SignatureReason.NOT_CMS, verifier.verify(byteArrayOf(1, 2, 3)).reason)
    }

    @Test
    fun `a timestamp over different bytes invalidates the message`() {
        val signed = CMSSignedData(pki.sign(content))
        val forged = pki.withTimestamp(signed, Instant.now(), imprintOver = "other".toByteArray())
        val result = verifier.verify(forged.encoded)
        assertFalse(result.verified)
        assertEquals(SignatureReason.TIMESTAMP_INVALID, result.reason)
        assertEquals(TimestampStatus.INVALID, result.timestampStatus)
    }

    @Test
    fun `an expired signer cannot pass by backdating its own signing time`() {
        // The attack: the signingTime attribute is set inside the expired certificate's validity.
        val backdated = Instant.now().minus(java.time.Duration.ofDays(7))
        val result = verifier.verify(pki.sign(content, signer = TestPki.Signer.EXPIRED, signingTime = backdated))
        assertFalse(result.verified, result.toString())
        assertEquals(SignatureReason.CHAIN_UNTRUSTED, result.reason)
    }

    @Test
    fun `a CA-issued certificate without a signing key usage is rejected`() {
        val result = verifier.verify(pki.sign(content, signer = TestPki.Signer.CA_USAGE_ONLY))
        assertEquals(SignatureReason.SIGNER_KEY_USAGE, result.reason)
    }

    @Test
    fun `a signer outside the configured pin is rejected even though it chains`() {
        val pinned = IsdsSignatureVerifier(listOf(pki.ca), setOf("0".repeat(64)))
        assertEquals(SignatureReason.SIGNER_NOT_PINNED, pinned.verify(pki.sign(content)).reason)
        val ok = IsdsSignatureVerifier(listOf(pki.ca), setOf(IsdsSignatureVerifier.sha256(pki.signer.encoded)))
        assertTrue(ok.verify(pki.sign(content)).verified)
    }

    @Test
    fun `an intact trusted signature verifies and returns its content`() {
        val result = verifier.verify(pki.sign(content))
        assertTrue(result.verified)
        assertEquals(SignatureReason.VERIFIED_NO_REVOCATION_CHECK, result.reason)
        assertEquals(TimestampStatus.ABSENT, result.timestampStatus)
        assertArrayEquals(content, result.content)
        assertEquals(64, result.signerCertificateSha256?.length)
    }

    @Test
    fun `a valid timestamp is verified and recorded`() {
        val at = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS)
        val result = verifier.verify(pki.sign(content, timestamp = true, at = at))
        assertTrue(result.verified, result.toString())
        assertEquals(TimestampStatus.VERIFIED, result.timestampStatus)
        assertEquals(at, result.timestampTime)
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int =
        (0..haystack.size - needle.size).firstOrNull { i -> needle.indices.all { haystack[i + it] == needle[it] } }
            ?: -1
}

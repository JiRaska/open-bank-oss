// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.oauth

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Vendor
import org.jose4j.jws.JsonWebSignature
import org.jose4j.keys.HmacKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.ECPublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

/** Each bank signing pin verifies exactly one algorithm: RS256 for RSA, ES256 for EC P-256. */
class HostedBankJwtVerifierPinTest {
    private val mapper = ObjectMapper()
    private val now = Instant.parse("2026-11-30T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val ec = ec("secp256r1")

    @Test
    fun `an EC P-256 pin verifies an ES256 realm token`() {
        val verifier = HostedBankJwtVerifier(mapper, mapOf("ec" to ec.public), clock)
        val owned = verifier.validateResponse(Vendor.CHATGPT, KEY, tokens("ES256", "ec", ec.private))
        assertNotNull(owned)
        assertEquals(CONNECTION, owned?.key?.connectionId)
    }

    @Test
    fun `RSA and EC pins coexist during the realm key rollover`() {
        val verifier = HostedBankJwtVerifier(mapper, mapOf("rsa" to rsa.public, "ec" to ec.public), clock)
        assertNotNull(verifier.validateResponse(Vendor.CHATGPT, KEY, tokens("RS256", "rsa", rsa.private)))
        assertNotNull(verifier.validateResponse(Vendor.CHATGPT, KEY, tokens("ES256", "ec", ec.private)))
    }

    @Test
    fun `a token cannot choose an algorithm other than the one its pin fixes`() {
        val verifier = HostedBankJwtVerifier(mapper, mapOf("rsa" to rsa.public, "ec" to ec.public), clock)
        // Correct signer, wrong kid: the RSA-signed token names the EC pin and vice versa.
        assertNull(verifier.validateResponse(Vendor.CHATGPT, KEY, tokens("RS256", "ec", rsa.private)))
        assertNull(verifier.validateResponse(Vendor.CHATGPT, KEY, tokens("ES256", "rsa", ec.private)))
        // An unpinned EC key under the pinned kid.
        assertNull(verifier.validateResponse(Vendor.CHATGPT, KEY, tokens("ES256", "ec", ec("secp256r1").private)))
        // A symmetric token under an asymmetric pin.
        val hmac = tokens("HS256", "ec", HmacKey(ByteArray(32) { 7 }))
        assertNull(verifier.validateResponse(Vendor.CHATGPT, KEY, hmac))
    }

    @Test
    fun `pins outside the accepted strength are refused at construction`() {
        val weakRsa = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        assertThrows<IllegalArgumentException> { HostedBankJwtVerifier(mapper, mapOf("w" to weakRsa.public), clock) }
        assertThrows<IllegalArgumentException> {
            HostedBankJwtVerifier(mapper, mapOf("p384" to ec("secp384r1").public), clock)
        }
        assertThrows<IllegalArgumentException> { HostedBankJwtVerifier(mapper, emptyMap(), clock) }
    }

    @Test
    fun `deployment pins parse RSA and EC SubjectPublicKeyInfo and reject anything else`() {
        val document = mapper.createObjectNode().apply {
            put("rsa", Base64.getEncoder().encodeToString(rsa.public.encoded))
            put("ec", Base64.getEncoder().encodeToString(ec.public.encoded))
        }
        val pins = HostedOAuthKeyPins.bank(document)
        assertTrue(pins["rsa"] is RSAPublicKey)
        assertTrue(pins["ec"] is ECPublicKey)
        val garbage = mapper.createObjectNode().put("x", Base64.getEncoder().encodeToString(ByteArray(64) { 1 }))
        assertThrows<IllegalArgumentException> { HostedOAuthKeyPins.bank(garbage) }
    }

    private fun ec(curve: String): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    private fun tokens(alg: String, kid: String, signer: java.security.Key): JsonNode =
        mapper.createObjectNode().apply {
            put("token_type", "DPoP")
            put("access_token", access(alg, kid, signer))
            put("refresh_expires_in", 600)
            put("refresh_token", "opaque-refresh-${UUID.randomUUID()}")
        }

    private fun access(alg: String, kid: String, signer: java.security.Key): String = JsonWebSignature().apply {
        algorithmHeaderValue = alg
        keyIdHeaderValue = kid
        key = signer
        if (signer !is PrivateKey) setDoKeyValidation(false)
        payload = mapper.writeValueAsString(
            mapOf(
                "iss" to "https://kc.open-bank.tech/realms/openbank-customers",
                "azp" to Vendor.CHATGPT.bankClientId,
                "aud" to "openbank-mcp-service",
                "sub" to "fixture-user",
                "sid" to "session",
                "typ" to "DPoP",
                "iat" to now.epochSecond,
                "exp" to now.plusSeconds(60).epochSecond,
                "party_id" to PARTY.toString(),
                "openbank_mcp_connection_id" to CONNECTION.toString(),
                "cnf" to mapOf("jkt" to KEY),
            ),
        )
    }.compactSerialization

    private companion object {
        val PARTY: UUID = UUID.fromString("11111111-1111-4111-8111-111111111111")
        val CONNECTION: UUID = UUID.fromString("22222222-2222-4222-8222-222222222222")
        val KEY = "A".repeat(43)
    }
}

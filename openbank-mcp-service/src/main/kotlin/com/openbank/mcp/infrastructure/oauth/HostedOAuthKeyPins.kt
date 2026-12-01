// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.oauth

import com.fasterxml.jackson.databind.JsonNode
import com.openbank.mcp.infrastructure.oauth.HostedBankTransitProof.Key
import com.openbank.mcp.infrastructure.oauth.HostedBankTransitProof.VendorKeys
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Vendor
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.InvalidKeySpecException
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Reads deployment-pinned public keys. Network responses cannot add or replace a pin. */
internal object HostedOAuthKeyPins {
    private const val MAX_KEY_ID_LENGTH = 128
    private const val MIN_KEY_LENGTH = 32
    private const val MAX_KEY_LENGTH = 8192
    private val BANK_KEY_TYPES = listOf("RSA", "EC")

    fun transit(document: JsonNode): Map<Vendor, VendorKeys> = Vendor.entries.associateWith { vendor ->
        val pins = document.path(vendor.bankClientId)
        VendorKeys(ecKey(pins.path("assertion")), ecKey(pins.path("dpop")))
    }

    /**
     * Customer realm signing pins. Each is a DER SubjectPublicKeyInfo; RSA and EC keys are both
     * accepted so the realm can move to ES256 with the old RSA pin still verifying live tokens.
     * The verifier binds each pin to exactly one algorithm.
     */
    fun bank(document: JsonNode): Map<String, PublicKey> {
        require(document.isObject && !document.isEmpty) { "Bank signing pins are required" }
        return document.properties().associate { (id, pin) ->
            require(id.length in 1..MAX_KEY_ID_LENGTH && pin.isTextual) { "Invalid bank signing pin" }
            id to bankKey(spec(pin))
        }
    }

    private fun bankKey(spec: X509EncodedKeySpec): PublicKey = BANK_KEY_TYPES.firstNotNullOfOrNull { type ->
        try {
            KeyFactory.getInstance(type).generatePublic(spec)
        } catch (_: InvalidKeySpecException) {
            null
        }
    } ?: throw IllegalArgumentException("Bank signing pin is neither an RSA nor an EC public key")

    private fun ecKey(pin: JsonNode): Key {
        val version = pin.path("version")
        require(version.isIntegralNumber && version.canConvertToInt()) { "A pinned Transit key version is required" }
        val key = KeyFactory.getInstance("EC").generatePublic(spec(pin.path("publicKeyDer"))) as ECPublicKey
        return Key(version.intValue(), key)
    }

    private fun spec(encoded: JsonNode): X509EncodedKeySpec {
        val value = encoded.textValue()?.takeIf { it.length in MIN_KEY_LENGTH..MAX_KEY_LENGTH }
            ?: error("A DER-encoded public key is required")
        return X509EncodedKeySpec(Base64.getDecoder().decode(value))
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.ReceiptSigner
import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Optional

/**
 * The published receipt key set (ADR-0401 D2): every key a receipt may name, each with its
 * validity window `[notBefore, notAfter)`. A verifier rejects a receipt whose `approvedAt` is
 * outside its key's window, so the same window is enforced HERE before anything is signed.
 *
 * - The CURRENT key is the signer's public key, with `openbank.delegation.receipt.not-before` /
 *   `not-after`. The `local` (dev/test) signer defaults to boot-1d .. boot+365d; any other signer
 *   needs both values set, or it publishes no current key and signs nothing (fail closed).
 * - RETIRED keys come from `openbank.delegation.receipt.retired-keys`, a JSON array of JWKs that
 *   carry their own `notBefore`/`notAfter`. Rotation (runbook) moves the current key there with
 *   `notAfter` = the rotation instant and configures the new one; old receipts stay verifiable for
 *   the 10-year evidence retention (ADR-0118), so retired keys are never deleted.
 */
@ApplicationScoped
class ReceiptKeySet(
    private val signer: ReceiptSigner,
    private val mapper: ObjectMapper,
    @ConfigProperty(name = "openbank.delegation.receipt.signer", defaultValue = "local")
    private val signerKind: String,
    // Optional<String>: application.yaml binds ${…:} placeholders, which SmallRye reads as no value.
    @ConfigProperty(name = "openbank.delegation.receipt.not-before") private val notBefore: Optional<String>,
    @ConfigProperty(name = "openbank.delegation.receipt.not-after") private val notAfter: Optional<String>,
    @ConfigProperty(name = "openbank.delegation.receipt.retired-keys") private val retired: Optional<String>,
) {
    private val boot: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS)

    /** The current key's window, or null when no current key may sign (missing config or no signer). */
    fun currentWindow(): Pair<Instant, Instant>? {
        val local = signerKind.trim().lowercase() == "local"
        val from = notBefore.map(Instant::parse)
            .orElse(if (local) boot.minus(1, ChronoUnit.DAYS) else null)
        val to = notAfter.map(Instant::parse)
            .orElse(if (local) boot.plus(LOCAL_VALIDITY_DAYS, ChronoUnit.DAYS) else null)
        return if (from != null && to != null && from.isBefore(to)) from to to else null
    }

    /** Refuses to sign a receipt whose approval time its key would not vouch for. */
    fun requireSigningWindow(approvedAt: Instant) {
        val (from, to) = currentWindow()
            ?: throw ReceiptSignerUnavailableException("signer_unconfigured: no validity window for the current key")
        if (approvedAt.isBefore(from) || !approvedAt.isBefore(to)) {
            throw ReceiptSignerUnavailableException(
                "signer_unconfigured: approval is outside the current key's window",
            )
        }
    }

    /** The published set: the current key (when one may sign) followed by every retired key. */
    fun keys(): Map<String, List<Map<String, Any>>> {
        val current = currentWindow()?.let { (from, to) ->
            runCatching { jwk(signer.kid, signer.publicKeyDer(), from, to) }.getOrNull()
        }
        return mapOf("keys" to listOfNotNull(current) + retiredKeys())
    }

    private fun retiredKeys(): List<Map<String, Any>> = retired.map { json ->
        mapper.readValue(json, object : TypeReference<List<Map<String, Any>>>() {}).onEach { key ->
            require(REQUIRED.all { key[it] is String }) { "a retired receipt key needs $REQUIRED" }
        }
    }.orElse(emptyList())

    private companion object {
        const val LOCAL_VALIDITY_DAYS = 365L
        val REQUIRED = listOf("kid", "x", "y", "notBefore", "notAfter")
        private const val COORDINATE = 32
        private const val UNCOMPRESSED = 0x04
        private val B64U = Base64.getUrlEncoder().withoutPadding()

        /** A P-256 SubjectPublicKeyInfo ends with 0x04 || X || Y; that tail is the whole JWK input. */
        fun jwk(kid: String, spki: ByteArray, from: Instant, to: Instant): Map<String, Any> {
            val point = spki.copyOfRange(spki.size - 2 * COORDINATE - 1, spki.size)
            require(point[0].toInt() == UNCOMPRESSED) { "receipt key is not an uncompressed P-256 point" }
            return linkedMapOf(
                "kty" to "EC",
                "crv" to "P-256",
                "kid" to kid,
                "alg" to "ES256",
                "use" to "sig",
                "x" to B64U.encodeToString(point.copyOfRange(1, 1 + COORDINATE)),
                "y" to B64U.encodeToString(point.copyOfRange(1 + COORDINATE, point.size)),
                "notBefore" to DateTimeFormatter.ISO_INSTANT.format(from),
                "notAfter" to DateTimeFormatter.ISO_INSTANT.format(to),
            )
        }
    }
}

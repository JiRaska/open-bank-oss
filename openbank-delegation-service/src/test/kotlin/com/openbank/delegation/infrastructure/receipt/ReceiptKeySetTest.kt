// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.receipt

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Optional

/** ADR-0401 D2: the published windows, and that nothing is signed outside the current one. */
class ReceiptKeySetTest {
    private val signer = LocalReceiptSigner()

    private fun keySet(
        kind: String = "local",
        from: String? = null,
        to: String? = null,
        retired: String? = null,
    ) = ReceiptKeySet(
        signer,
        ObjectMapper(),
        kind,
        Optional.ofNullable(from),
        Optional.ofNullable(to),
        Optional.ofNullable(retired),
    )

    @Test
    fun `the local signer gets a window around boot and publishes its key with it`() {
        val set = keySet()
        set.requireSigningWindow(Instant.now())
        val key = set.keys().getValue("keys").single()
        assertThat(key).containsEntry("kid", signer.kid).containsEntry("crv", "P-256").containsKeys("x", "y")
        assertThat(Instant.parse(key["notBefore"] as String)).isBefore(Instant.now())
        assertThat(Instant.parse(key["notAfter"] as String)).isAfter(Instant.now())
    }

    @Test
    fun `a managed key with no configured window signs nothing and publishes no current key`() {
        val set = keySet(kind = "kms")
        assertThatThrownBy { set.requireSigningWindow(Instant.now()) }
            .isInstanceOf(ReceiptSignerUnavailableException::class.java).hasMessageStartingWith("signer_unconfigured")
        assertThat(set.keys().getValue("keys")).isEmpty()
    }

    @Test
    fun `an approval outside the current key's window is refused`() {
        val set = keySet(kind = "kms", from = "2026-01-01T00:00:00Z", to = "2027-01-01T00:00:00Z")
        set.requireSigningWindow(Instant.parse("2026-06-01T00:00:00Z"))
        assertThatThrownBy { set.requireSigningWindow(Instant.parse("2027-01-01T00:00:00Z")) }
            .isInstanceOf(ReceiptSignerUnavailableException::class.java)
        assertThatThrownBy { set.requireSigningWindow(Instant.parse("2025-12-31T23:59:59Z")) }
            .isInstanceOf(ReceiptSignerUnavailableException::class.java)
    }

    @Test
    fun `retired keys stay published with their own windows, and a malformed one fails loudly`() {
        val old = """[{"kty":"EC","crv":"P-256","kid":"r-2025","x":"AA","y":"AA",""" +
            """"notBefore":"2025-01-01T00:00:00Z","notAfter":"2026-01-01T00:00:00Z"}]"""
        val keys = keySet(retired = old).keys().getValue("keys")
        assertThat(keys.map { it["kid"] }).containsExactly(signer.kid, "r-2025")
        assertThatThrownBy { keySet(retired = """[{"kid":"no-window","x":"AA","y":"AA"}]""").keys() }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}

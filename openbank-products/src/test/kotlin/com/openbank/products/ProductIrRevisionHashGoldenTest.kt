// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.products

import com.openbank.libs.audit.AuditChain
import com.openbank.libs.product.ir.ProductIrCanonical
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.productrevision.RevisionIdentity
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.UUID

/**
 * Golden pins for the `product-ir-revision` pack-hash family (ADR-0352 §4).
 *
 * Every other revisionHash test compares the hash with itself (determinism, reorder invariance), so a
 * refactor of [ProductIrCanonical] that changed the algorithm consistently would stay green while every
 * signed revision and every contract pin stopped verifying. These literals are what origin/main produced
 * on 2026-12-02 and are append-only (`pack-hash-stability` gate): a changed canonical form needs a new
 * irVersion / signing domain, never an edited golden.
 *
 * The inputs are FROZEN copies under `src/test/resources/pack-hash-golden/product-ir/` (byte copies of
 * `ir/savings-fixed.json` and `ir/term-deposit.json` at pinning time), so evolving a reference product
 * does not touch these goldens.
 */
class ProductIrRevisionHashGoldenTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/pack-hash-golden/product-ir/$name")) { "missing $name" }
            .readBytes()
            .toString(Charsets.UTF_8)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `savings-fixed revisionHash is pinned`() {
        assertThat(ProductIrParser.parse(fixture("savings-fixed.json")).revisionHash).isEqualTo(SAVINGS_FIXED_HASH)
    }

    @Test
    fun `savings-fixed authored with short-scale decimals and another key order hashes to the same golden`() {
        // 0.025 / 0.01 / 2.00 instead of 0.0250000000 / 0.0100000000 / 2.0000: fixed-scale formatting is part
        // of the algorithm, so this pins it, not just the determinism of one spelling.
        val authored = fixture("savings-fixed.authored.json")
        assertThat(authored).contains("\"0.025\"").doesNotContain("0.0250000000")
        val rev = ProductIrParser.parse(authored)
        assertThat(rev.revisionHash).isEqualTo(SAVINGS_FIXED_HASH)
        assertThat(ProductIrCanonical.revisionHash(rev)).isEqualTo(SAVINGS_FIXED_HASH)
    }

    @Test
    fun `savings-fixed canonical bytes hash with the audit chain digest`() {
        val canonical = ProductIrCanonical.canonicalJson(ProductIrParser.parse(fixture("savings-fixed.json")))
        assertThat(AuditChain.sha256Hex(canonical)).isEqualTo(SAVINGS_FIXED_HASH)
    }

    @Test
    fun `term-deposit revisionHash is pinned`() {
        assertThat(ProductIrParser.parse(fixture("term-deposit.json")).revisionHash).isEqualTo(TERM_DEPOSIT_HASH)
    }

    @Test
    fun `IR v2 revisionHashes are pinned (DSL-authored, frozen 2026-12-12)`() {
        assertThat(ProductIrParser.parse(fixture("savings-v2-capitalisation.json")).revisionHash)
            .isEqualTo(SAVINGS_V2_CAPITALISATION_HASH)
        assertThat(ProductIrParser.parse(fixture("savings-v2-fee-floor.json")).revisionHash)
            .isEqualTo(SAVINGS_V2_FEE_FLOOR_HASH)
    }

    @Test
    fun `savings-fixed signing-input envelope digest is pinned`() {
        val identity = RevisionIdentity("SAVINGS-FIXED", REVISION_ID, 1, 1, SAVINGS_FIXED_HASH)
        assertThat(sha256Hex(identity.signingInput())).isEqualTo(SAVINGS_FIXED_ENVELOPE)
    }

    @Test
    fun `term-deposit signing-input envelope digest is pinned`() {
        val identity = RevisionIdentity("TERM-DEPOSIT-12M", REVISION_ID, 3, 1, TERM_DEPOSIT_HASH)
        assertThat(sha256Hex(identity.signingInput())).isEqualTo(TERM_DEPOSIT_ENVELOPE)
    }

    private companion object {
        val REVISION_ID: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        const val SAVINGS_FIXED_HASH = "7110400e90dab544d4e97858225e6240b8a61b888d2c14c09d1d50effa854c3e"
        const val TERM_DEPOSIT_HASH = "a2de3c95e2fa45fb96bdc5236ecee29899d308dfa39df81f0c42a49a2cab52df"
        const val SAVINGS_V2_CAPITALISATION_HASH = "de2abc12a362975315a14001b619824c0cd2456a8b4aff9ef0ff6a286691942d"
        const val SAVINGS_V2_FEE_FLOOR_HASH = "512da97de0acb9baa1bb6acbb73205c855c232648c02ad24b2ef99e51f78ff0a"
        const val SAVINGS_FIXED_ENVELOPE = "bcb76e67c543484f868848dabf891a7a6edb48c7bb0b087808ba445d09323743"
        const val TERM_DEPOSIT_ENVELOPE = "cd456f85ab3f3b3c7cc82f693283fec19183c69531dd505177dceee6ddea8578"
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.shadow

import com.openbank.account.application.port.out.StoredRevisionIr
import com.openbank.account.domain.model.ProductRevisionPin
import com.openbank.account.domain.model.ShadowLegacyOpening
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.RevisionIdentity
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * The opening shadow's test IR is the committed reference product `openbank-products/ir/current-account.json`
 * (its `onOpen` schedules the maintenance fee and sends a welcome notice), read from the file rather than
 * restated, so agreement is asserted against the artifact the catalog may publish.
 */
object ShadowFixtures {
    val CURRENT_ACCOUNT: String =
        Files.readString(Path.of("..", "openbank-products", "ir", "current-account.json")).trim()

    const val SECRET = "test-only-ir-signing-secret-not-for-production"
    val signer = HmacIrSigner(SECRET.toByteArray(), "product-ir-publish")
    val CONTENT_HASH: String = "c".repeat(64)
    val OPENED_AT: Instant = Instant.parse("2026-12-11T09:30:00Z")

    fun parse(ir: String = CURRENT_ACCOUNT): ProductRevisionIr = ProductIrParser.parse(ir)

    fun identity(revisionId: UUID, ir: String = CURRENT_ACCOUNT): RevisionIdentity {
        val rev = parse(ir)
        return RevisionIdentity(rev.productCode, revisionId, 1, rev.irVersion, rev.revisionHash)
    }

    /** A committed opening pinned to [revisionId]; [irHash] null models a revision without IR. */
    fun opening(
        revisionId: UUID = UUID.randomUUID(),
        currency: String = "EUR",
        irHash: String? = parse().revisionHash,
    ) = ShadowLegacyOpening(
        accountId = UUID.randomUUID(),
        currency = currency,
        openedAt = OPENED_AT,
        pin = ProductRevisionPin(
            offeringId = UUID.randomUUID(),
            productCode = "CURRENT-ACCOUNT",
            revisionId = revisionId,
            revisionNumber = 1,
            contentHash = CONTENT_HASH,
            irRevisionHash = irHash,
            irVersion = irHash?.let { 1 },
            pinnedAt = OPENED_AT,
        ),
    )

    /** The catalog's answer for [revisionId]: the reference IR, signed over its identity. */
    fun signed(revisionId: String, ir: String = CURRENT_ACCOUNT): StoredRevisionIr {
        val identity = identity(UUID.fromString(revisionId), ir)
        return StoredRevisionIr(
            revisionId,
            true,
            identity.revisionHash,
            ir,
            signer.sign(identity),
            identity = identity,
            contentHash = CONTENT_HASH,
        )
    }
}

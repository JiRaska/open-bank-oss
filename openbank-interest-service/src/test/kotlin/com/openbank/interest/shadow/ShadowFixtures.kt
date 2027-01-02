// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.shadow

import com.openbank.interest.domain.shadow.ShadowLegacyAccrual
import com.openbank.interest.domain.shadow.ShadowLegacyCapitalization
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.productrevision.HmacIrSigner
import com.openbank.libs.productrevision.RevisionIdentity
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

/**
 * The interest shadow's test IR is the committed reference product `openbank-products/ir/savings-czk.json`
 * (ADR-0352 phase 3), read from the file rather than restated, so the parity the tests assert is parity
 * with the artifact the catalog may publish — not with a hand-kept copy of it.
 */
object ShadowFixtures {
    val SAVINGS_CZK: String = Files.readString(Path.of("..", "openbank-products", "ir", "savings-czk.json")).trim()

    private const val CAPITALISE_RULE =
        ",{\"action\":{\"type\":\"CAPITALISE_INTEREST\"},\"ruleId\":\"scheduled.capitalise\"," +
            "\"trigger\":\"CAPITALISATION\"}"

    /** The onOpen schedule of that rule; the parser refuses a schedule whose tag no rule consumes. */
    private const val CAPITALISE_SCHEDULE =
        ",{\"action\":{\"cadence\":\"MONTHLY\",\"hook\":\"scheduled\",\"tag\":\"CAPITALISATION\"," +
            "\"type\":\"SCHEDULE\"},\"ruleId\":\"open.schedule-capitalisation\"}"

    const val SECRET = "test-only-ir-signing-secret-not-for-production"
    val signer = HmacIrSigner(SECRET.toByteArray(), "product-ir-publish")

    /** The reference IR with its annual rate replaced; [rate] is a canonical scale-10 decimal. */
    fun withRate(rate: String): String = SAVINGS_CZK.replace("\"rate\":\"0.0300000000\"", "\"rate\":\"$rate\"")
        .also { require(it != SAVINGS_CZK || rate == "0.0300000000") { "reference rate literal moved" } }

    /** [ir] without its `CAPITALISE_INTEREST` rule: a product that accrues and never says what becomes of it. */
    fun withoutCapitaliseRule(ir: String = SAVINGS_CZK): String =
        listOf(CAPITALISE_RULE, CAPITALISE_SCHEDULE).fold(ir) { acc, literal ->
            require(literal in acc) { "reference capitalise literal moved" }
            acc.replace(literal, "")
        }

    /** The reference IR whose accrue rule applies only to one customer segment, which interest never supplies. */
    fun withConditionalAccrue(): String = SAVINGS_CZK.replace(
        "\"trigger\":\"ACCRUAL\"}",
        "\"trigger\":\"ACCRUAL\",\"when\":{\"attribute\":\"SEGMENT\",\"operator\":\"EQ\"," +
            "\"textValue\":\"PREMIUM\",\"type\":\"comparison\"}}",
    ).also { require(it != SAVINGS_CZK) { "reference accrue rule literal moved" } }

    /** An IR v2 revision with a MATURE rule on [trigger], ahead of the interest rule that runs on it. */
    fun withMatureBeforeCapitalise(trigger: String = "CAPITALISATION"): String = SAVINGS_CZK
        .replace("\"irVersion\":1", "\"irVersion\":2")
        .replace(
            "\"scheduled\":[",
            "\"scheduled\":[{\"action\":{\"type\":\"MATURE\"},\"ruleId\":\"scheduled.mature\",\"trigger\":\"$trigger\"},",
        )
        .replace(
            "\"productCode\":\"SAVINGS-CZK\"}",
            "\"productCode\":\"SAVINGS-CZK\",\"termDeposit\":{\"maturityAction\":\"CAPITALISE\"," +
                "\"ruleId\":\"term.main\",\"termMonths\":12}}",
        )
        .also { require("MATURE" in it && "termDeposit" in it && "\"irVersion\":2" in it) { "reference moved" } }

    /** The reference IR with [rule] added last on its schedule. */
    fun withLastRule(rule: String): String =
        SAVINGS_CZK.replace("\"trigger\":\"CAPITALISATION\"}]", "\"trigger\":\"CAPITALISATION\"},$rule]")
            .also { require(it != SAVINGS_CZK) { "reference schedule literal moved" } }

    /** The reference IR paying [rate] as a TIERED rate with one band. */
    fun withSingleTier(rate: String): String = SAVINGS_CZK
        .replace("\"rate\":\"0.0300000000\",", "")
        .replace(
            "\"rateType\":\"FIXED\"",
            "\"rateType\":\"TIERED\",\"tiers\":[{\"from\":\"0.0000\",\"rate\":\"$rate\"}]",
        )
        .also {
            require("TIERED" in it && "\"rate\":\"0.0300000000\",\"rateType" !in it) { "reference rate literal moved" }
        }

    /** The reference IR whose capitalise rule applies only from [threshold] CZK of balance. */
    fun withConditionalCapitalise(threshold: String): String = SAVINGS_CZK.replace(
        "\"trigger\":\"CAPITALISATION\"}",
        "\"trigger\":\"CAPITALISATION\",\"when\":{\"attribute\":\"BALANCE\",\"currency\":\"CZK\"," +
            "\"operator\":\"GTE\",\"threshold\":\"$threshold\",\"type\":\"comparison\"}}",
    ).also { require(it != SAVINGS_CZK) { "reference capitalise rule literal moved" } }

    fun withDayCount(dayCount: String): String =
        SAVINGS_CZK.replace("\"dayCount\":\"ACT_365_FIXED\"", "\"dayCount\":\"$dayCount\"")

    /** The catalog content hash the fixtures' accounts were pinned with. */
    val CONTENT_HASH: String = "c".repeat(64)

    fun identity(revisionId: String, ir: String = SAVINGS_CZK): RevisionIdentity {
        val rev = parse(ir)
        return RevisionIdentity(rev.productCode, UUID.fromString(revisionId), 1, rev.irVersion, rev.revisionHash)
    }

    fun parse(ir: String = SAVINGS_CZK): ProductRevisionIr = ProductIrParser.parse(ir)

    fun accrual(
        balance: String,
        accrued: String,
        date: LocalDate = LocalDate.of(2028, 2, 29),
        decidedByPin: Boolean = true,
        revisionId: String? = UUID.randomUUID().toString(),
        currency: String = "CZK",
    ) = ShadowLegacyAccrual(
        sourceId = UUID.randomUUID(),
        accountId = UUID.randomUUID(),
        productId = "savings",
        currency = currency,
        productRevisionId = revisionId,
        pinnedContentHash = CONTENT_HASH,
        accrualDate = date,
        balance = BigDecimal(balance),
        accruedAmount = BigDecimal(accrued),
        decidedByPin = decidedByPin,
    )

    fun capitalization(totalAccrued: String, gross: String, tax: String = "0") = ShadowLegacyCapitalization(
        sourceId = UUID.randomUUID(),
        accountId = UUID.randomUUID(),
        productId = "savings",
        currency = "CZK",
        productRevisionId = UUID.randomUUID().toString(),
        pinnedContentHash = CONTENT_HASH,
        periodTo = LocalDate.of(2028, 2, 29),
        totalAccrued = BigDecimal(totalAccrued),
        grossAmount = BigDecimal(gross),
        taxAmount = BigDecimal(tax),
    )
}

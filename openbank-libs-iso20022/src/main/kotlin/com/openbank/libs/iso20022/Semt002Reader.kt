// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import com.openbank.libs.domain.portfolio.PortfolioQuantityBasis
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import javax.xml.stream.XMLStreamException

/** semt.002 `FinancialInstrumentQuantity33Choice`, mapped explicitly to the shared quantity dimension. */
typealias HoldingQuantityType = PortfolioQuantityBasis

/** One `BalForAcct` of a statement of holdings: one instrument in the safekeeping account. */
data class SecuritiesHolding(
    val isin: String,
    /** ISO 10962 CFI (`ClssfctnFinInstrm`), or null when the custodian did not state one. */
    val cfi: String?,
    val quantity: BigDecimal,
    val quantityType: HoldingQuantityType,
    /** `AcctBaseCcyAmts/HldgVal/Amt`, SIGNED (`Sgn` false = negative); null when not stated. */
    val holdingValue: BigDecimal?,
    val holdingValueCurrency: String?,
)

/** A complete, single-page semt.002 statement of holdings for one safekeeping account. */
data class SecuritiesHoldingsStatement(
    val statementId: String?,
    /** The date the holdings are stated at (`StmtDtTm`, its date AS WRITTEN). */
    val statementDate: LocalDate,
    val safekeepingAccount: String,
    val holdings: List<SecuritiesHolding>,
)

/**
 * Thrown when a semt.002 cannot be read into a [SecuritiesHoldingsStatement]. An
 * [IllegalArgumentException], so a malformed upload is a 400 fleet-wide, never a 500.
 */
class Semt002ParseException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Reads a custodian's ISO 20022 `semt.002` (SecuritiesBalanceCustodyReport) statement of holdings
 * (ADR-0337 amendment). Elements are matched by LOCAL name, so any `semt.002.001.xx` namespace
 * reads; the vendored `semt.002.001.11.xsd` is a working subset and is held to the fixtures, not to
 * inbound files (a real custodian file carries optional elements the subset does not model).
 *
 * Refuses, rather than half-reads, every shape that would make the result something other than the
 * whole holding at the statement date:
 * - a page of a multi-page report (`Pgntn` other than page 1 and last page) — one page is not the
 *   portfolio;
 * - a delta report (`UpdTp` other than `COMP`) — changes are not a snapshot;
 * - a balance without an ISIN — the return reports per ISIN, and a description is not an identity;
 * - the same ISIN twice — two lines for one instrument cannot both be the holding.
 *
 * XXE-hardened through [StaxMessage] (the input is an upload). Safe to share across threads.
 */
class Semt002Reader {
    private val validated by lazy { ValidatedXml(SCHEMA) }

    /** Check XSD and [read] invariants in one pass. Throws [Semt002ParseException] on invalid input. */
    fun validateAndRead(xml: String): SecuritiesHoldingsStatement {
        val fields = Semt002Handler()
        validated.parse(xml, fields, ::fail)
        return convert {
            checkPage(fields.page, fields.last)
            checkUpdate(fields.updateType)
            val date = date(fields.date, fields.dateTime)
            val account = fields.account ?: fail("missing SfkpgAcct/Id")
            val holdings = fields.balances.mapIndexed { i, balance -> balance.holding(i + 1) }
            statement(fields.statementId, date, account, holdings)
        }
    }

    fun read(xml: ByteArray): SecuritiesHoldingsStatement = try {
        convert { mapDocument(StaxMessage.parse(xml)) }
    } catch (e: XMLStreamException) {
        throw Semt002ParseException("semt.002 is not well-formed XML: ${e.message}", e)
    }

    private inline fun convert(block: () -> SecuritiesHoldingsStatement): SecuritiesHoldingsStatement = try {
        block()
    } catch (e: DateTimeParseException) {
        throw Semt002ParseException("semt.002 carries an invalid date: ${e.parsedString}", e)
    } catch (e: NumberFormatException) {
        throw Semt002ParseException("semt.002 carries an invalid number: ${e.message}", e)
    }

    fun read(xml: String): SecuritiesHoldingsStatement = read(xml.toByteArray(Charsets.UTF_8))

    private fun mapDocument(root: StaxMessage.Field): SecuritiesHoldingsStatement {
        val report = root.child("SctiesBalCtdyRpt") ?: fail("missing SctiesBalCtdyRpt")
        report.child("Pgntn")?.let { pg ->
            checkPage(pg.child("PgNb")?.text(), pg.child("LastPgInd")?.textContent?.trim())
        }
        val general = report.child("StmtGnlDtls") ?: fail("missing StmtGnlDtls")
        val updateType = general.child("UpdTp")?.let { (it.child("Cd") ?: it.child("Prtry"))?.text() }
        checkUpdate(updateType)
        val choice = general.child("StmtDtTm") ?: fail("missing StmtGnlDtls/StmtDtTm")
        val statementDate = date(choice.child("Dt")?.text(), choice.child("DtTm")?.text())
        val account = report.child("SfkpgAcct")?.child("Id")?.text() ?: fail("missing SfkpgAcct/Id")
        val holdings = report.children("BalForAcct").mapIndexed { i, bal -> holding(i + 1, bal) }
        return statement(general.child("StmtId")?.text(), statementDate, account, holdings)
    }

    private fun holding(n: Int, bal: StaxMessage.Field): SecuritiesHolding {
        val isin = bal.child("FinInstrmId")?.child("ISIN")?.text() ?: fail("BalForAcct[$n] has no FinInstrmId/ISIN")
        val cfi = bal.child("FinInstrmAttrbts")?.child("ClssfctnTp")?.child("ClssfctnFinInstrm")?.text()
        val qtyChoice = bal.child("AggtBal")?.child("Qty")?.child("Qty")
            ?: fail("BalForAcct[$n] ($isin) has no AggtBal/Qty/Qty")
        val (type, quantityEl) = QUANTITY_ELEMENTS.firstNotNullOfOrNull { (name, type) ->
            qtyChoice.child(name)?.let { type to it }
        } ?: fail("BalForAcct[$n] ($isin) states no Unit, FaceAmt or AmtsdVal quantity")
        val holdingValue = bal.child("AcctBaseCcyAmts")?.child("HldgVal")
        val amount = holdingValue?.child("Amt")
        return BalanceFields().also {
            it.isin = isin
            it.cfi = cfi
            it.type = type
            it.quantity = quantityEl.text()
            it.amount = amount?.text()
            it.currency = amount?.currency
            it.sign = holdingValue?.child("Sgn")?.textContent?.trim()
        }.holding(n)
    }

    private fun StaxMessage.Field.text(): String? = textContent.trim().takeIf { it.isNotEmpty() }

    companion object {
        const val SCHEMA = "semt.002.001.11.xsd"
    }
}

private fun checkPage(page: String?, indicator: String?) {
    val last = indicator?.xmlBoolean("Pgntn/LastPgInd") ?: fail("missing Pgntn/LastPgInd")
    if (page != "1" || !last) {
        fail("is page $page (last=$last) of a paginated report; upload the complete statement as one page")
    }
}

private fun checkUpdate(updateType: String?) {
    if (updateType != "COMP") fail("UpdTp is '$updateType'; only a complete (COMP) statement is a snapshot")
}

private fun statement(
    id: String?,
    date: LocalDate,
    account: String,
    holdings: List<SecuritiesHolding>,
): SecuritiesHoldingsStatement {
    holdings.groupingBy { it.isin }.eachCount().entries.firstOrNull { it.value > 1 }?.let {
        fail("states ISIN ${it.key} more than once")
    }
    return SecuritiesHoldingsStatement(id, date, account, holdings)
}

private fun BalanceFields.holding(n: Int): SecuritiesHolding {
    val identifier = isin ?: fail("BalForAcct[$n] has no FinInstrmId/ISIN")
    val magnitude = amount?.let { BigDecimal(it) }
    if (magnitude?.signum() == -1) fail("BalForAcct[$n] ($identifier) holding amount is negative")
    val positive = sign?.xmlBoolean("BalForAcct[$n]/HldgVal/Sgn") ?: true
    return SecuritiesHolding(
        isin = identifier,
        cfi = cfi,
        quantity = BigDecimal(quantity ?: fail("BalForAcct[$n] ($identifier) quantity is empty")),
        quantityType = type,
        holdingValue = magnitude?.let { if (positive) it else it.negate() },
        holdingValueCurrency = currency?.takeIf { it.isNotBlank() },
    )
}

/** Preserve the custodian's calendar day without shifting the offset. */
private fun date(day: String?, timestamp: String?): LocalDate {
    day?.let { return LocalDate.parse(it) }
    val raw = timestamp ?: fail("StmtDtTm states neither Dt nor DtTm")
    return runCatching {
        OffsetDateTime.parse(raw).toLocalDate()
    }.getOrElse { LocalDateTime.parse(raw).toLocalDate() }
}

private fun fail(detail: String): Nothing = throw Semt002ParseException("semt.002 $detail")

private fun String.xmlBoolean(field: String): Boolean = when (this) {
    "true", "1" -> true
    "false", "0" -> false
    else -> fail("$field is not an XML boolean")
}

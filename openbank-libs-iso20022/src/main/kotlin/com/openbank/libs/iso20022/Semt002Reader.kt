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
import javax.xml.stream.XMLStreamReader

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
        val fields = StatementFields()
        fields.parse(xml)
        convert { fields.result() }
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

/** Standalone statements accept multiple revisions, but only direct children on the selected paths. */
private class StatementFields : StaxMessage() {
    private val report = Section()
    private val pagination = Section()
    private val page = Leaf()
    private val last = Leaf()
    private val general = Section()
    private val update = Section()
    private val code = Leaf()
    private val proprietary = Leaf()
    private val choice = Section()
    private val day = Leaf()
    private val timestamp = Leaf()
    private val account = Section()
    private val identifier = Leaf()
    private val statementId = Leaf()
    private val position = Position()
    private val holdings = mutableListOf<SecuritiesHolding>()
    private var holdingError: IllegalArgumentException? = null

    override fun finished(field: Section) {
        if (field !== position) return
        // A malformed tail or invalid statement header takes precedence over a bad holding.
        try {
            holdings.add(position.result(holdings.size + 1))
        } catch (failure: IllegalArgumentException) {
            holdingError = failure
        }
        position.reset()
    }

    override fun start(reader: XMLStreamReader) {
        val name = reader.localName
        when {
            depth == 2 && name == "SctiesBalCtdyRpt" -> report.open()
            report.direct() -> when (name) {
                "Pgntn" -> pagination.open()
                "StmtGnlDtls" -> general.open()
                "SfkpgAcct" -> account.open()
                "BalForAcct" -> if (holdingError == null) position.open()
            }
            position.active -> position.field(name, reader)
            else -> details(name)
        }
    }

    private fun details(name: String) {
        when (name) {
            "PgNb" -> page.childOf(pagination)
            "LastPgInd" -> last.childOf(pagination)
            "StmtId" -> statementId.childOf(general)
            "UpdTp" -> update.childOf(general)
            "Cd" -> code.childOf(update)
            "Prtry" -> proprietary.childOf(update)
            "StmtDtTm" -> choice.childOf(general)
            "Dt" -> day.childOf(choice)
            "DtTm" -> timestamp.childOf(choice)
            "Id" -> identifier.childOf(account)
        }
    }

    fun result(): SecuritiesHoldingsStatement {
        if (!report.found) fail("missing SctiesBalCtdyRpt")
        if (pagination.found) checkPage(page.nonBlank, last.value)
        if (!general.found) fail("missing StmtGnlDtls")
        checkUpdate(if (code.found) code.nonBlank else proprietary.nonBlank)
        if (!choice.found) fail("missing StmtGnlDtls/StmtDtTm")
        val date = date(day.nonBlank, timestamp.nonBlank)
        val id = identifier.nonBlank ?: fail("missing SfkpgAcct/Id")
        holdingError?.let { throw it }
        return statement(statementId.nonBlank, date, id, holdings)
    }

    private inner class Position : Section() {
        private val slots = mutableListOf<Section>()

        fun reset() {
            level = 0
            currency = null
            for (slot in slots) {
                slot.level = 0
                if (slot is Leaf) slot.value = null
            }
        }

        private fun <T : Section> T.slot(): T = also { slots.add(it) }

        private val instrument = Section().slot()
        private val isin = Leaf().slot()
        private val attributes = Section().slot()
        private val classification = Section().slot()
        private val cfi = Leaf().slot()
        private val aggregate = Section().slot()
        private val quantity = Section().slot()
        private val units = Section().slot()
        private val unit = Leaf().slot()
        private val face = Leaf().slot()
        private val amortised = Leaf().slot()
        private val amounts = Section().slot()
        private val value = Section().slot()
        private val amount = Leaf().slot()
        private val sign = Leaf().slot()
        private var currency: String? = null

        fun field(name: String, reader: XMLStreamReader) {
            when (name) {
                "FinInstrmId" -> instrument.childOf(this)
                "ISIN" -> isin.childOf(instrument)
                "FinInstrmAttrbts" -> attributes.childOf(this)
                "ClssfctnTp" -> classification.childOf(attributes)
                "ClssfctnFinInstrm" -> cfi.childOf(classification)
                "AcctBaseCcyAmts" -> amounts.childOf(this)
                "HldgVal" -> value.childOf(amounts)
                "Sgn" -> sign.childOf(value)
                "Amt" -> if (value.direct() && !amount.found) {
                    currency = reader.getAttributeValue("", "Ccy")
                    amount.open()
                }
                else -> quantityField(name)
            }
        }

        private fun quantityField(name: String) {
            when (name) {
                "AggtBal" -> aggregate.childOf(this)
                "Qty" -> when {
                    aggregate.direct() -> quantity.open()
                    quantity.direct() -> units.open()
                }
                "Unit" -> unit.childOf(units)
                "FaceAmt" -> face.childOf(units)
                "AmtsdVal" -> amortised.childOf(units)
            }
        }

        fun result(n: Int): SecuritiesHolding {
            val id = isin.nonBlank ?: fail("BalForAcct[$n] has no FinInstrmId/ISIN")
            if (!units.found) fail("BalForAcct[$n] ($id) has no AggtBal/Qty/Qty")
            val fields = BalanceFields()
            fields.isin = id
            fields.cfi = cfi.nonBlank
            val selected = when {
                unit.found -> unit
                face.found -> face
                amortised.found -> amortised
                else -> fail("BalForAcct[$n] ($id) states no Unit, FaceAmt or AmtsdVal quantity")
            }
            fields.type = when (selected) {
                unit -> HoldingQuantityType.UNIT
                face -> HoldingQuantityType.FACE_AMOUNT
                else -> HoldingQuantityType.AMORTISED_VALUE
            }
            fields.quantity = selected.nonBlank
            fields.amount = amount.nonBlank
            fields.currency = currency
            fields.sign = sign.value
            return fields.holding(n)
        }
    }
}

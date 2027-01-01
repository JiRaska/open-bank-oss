// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class Semt002ReaderTest {
    private val reader = Semt002Reader()
    private val validator = Iso20022Validator.forSchema(Semt002Reader.SCHEMA)
    private val fixture = requireNotNull(javaClass.getResource("/semt002/pension-co-2026-12-31.xml")).readText()

    @Test
    fun `validated statement isolates balance fields and statement choices`() {
        val xml = fixture.replace("<Dt>2026-12-31</Dt>", "<DtTm>2026-12-31T23:59:00-03:00</DtTm>")
            .replace("<Cd>COMP</Cd>", "<Prtry>COMP</Prtry>")
            .replaceFirst("<Sgn>true</Sgn>", "<Sgn>0</Sgn>")
            .replace("<Unit>12000</Unit>", "<AmtsdVal>12000</AmtsdVal>")
        assertThat(reader.validateAndRead(xml)).isEqualTo(reader.read(xml))
        assertThat(reader.validateAndRead(fixture)).isEqualTo(reader.read(fixture))
    }

    @Test
    fun `validated statement checks completeness and duplicate holdings only after XSD`() {
        val duplicate = fixture.replace("CZ0001006266", "CZ0001005037")
        assertThatThrownBy { reader.validateAndRead(duplicate) }.hasMessageContaining("more than once")
        assertThatThrownBy { reader.validateAndRead(duplicate + "<extra/>") }.hasMessageContaining("non-conforming")
        assertThatThrownBy { reader.validateAndRead(fixture.replace("<PgNb>1", "<PgNb>2")) }
            .hasMessageContaining("paginated")
    }

    @Test
    fun `validated read preserves all fields`() {
        val xml = fixture
        assertThat(reader.validateAndRead(xml)).isEqualTo(reader.read(xml))
    }

    @Test
    fun `the fixture conforms to the vendored semt_002_001_11 schema`() {
        assertThat(validator.validate(fixture)).isEqualTo(Iso20022ValidationResult.Valid)
    }

    @Test
    fun `the schema is not vacuous - an out-of-order element fails it`() {
        val swapped = fixture.replaceFirst("<SfkpgAcct>", "<SfkpgAcctX>").replaceFirst("</SfkpgAcct>", "</SfkpgAcctX>")
        assertThat(validator.validate(swapped)).isInstanceOf(Iso20022ValidationResult.Invalid::class.java)
        val badCfi = fixture.replaceFirst("DBFTFB", "DB1")
        assertThat(validator.validate(badCfi)).isInstanceOf(Iso20022ValidationResult.Invalid::class.java)
    }

    @Test
    fun `reads statement date, account and every holding`() {
        val s = reader.read(fixture)

        assertThat(s.statementId).isEqualTo("CUST-PS-20261231")
        assertThat(s.statementDate).isEqualTo(LocalDate.of(2026, 12, 31))
        assertThat(s.safekeepingAccount).isEqualTo("PSCO-OWN-0001")
        assertThat(s.holdings.map { it.isin })
            .containsExactly("CZ0001005037", "CZ0001006266", "IE00B4L5Y983", "CZ0008008018")
        val bond = s.holdings.first()
        assertThat(bond.cfi).isEqualTo("DBFTFB")
        assertThat(bond.quantityType).isEqualTo(HoldingQuantityType.FACE_AMOUNT)
        assertThat(bond.quantity).isEqualByComparingTo("10000000")
        assertThat(bond.holdingValue).isEqualByComparingTo("9875000.00")
        assertThat(bond.holdingValueCurrency).isEqualTo("CZK")
        assertThat(s.holdings[2].quantityType).isEqualTo(HoldingQuantityType.UNIT)
    }

    @Test
    fun `a statement with no balances is an empty holding, not an error`() {
        val empty = fixture.replace(Regex("(?s)<BalForAcct>.*</BalForAcct>"), "")
        assertThat(validator.validate(empty)).isEqualTo(Iso20022ValidationResult.Valid)
        assertThat(reader.read(empty).holdings).isEmpty()
    }

    @Test
    fun `Sgn false makes the holding value negative`() {
        val xml = fixture.replaceFirst("<Sgn>true</Sgn>", "<Sgn>false</Sgn>")
        assertThat(reader.read(xml).holdings.first().holdingValue).isEqualByComparingTo(BigDecimal("-9875000.00"))
    }

    @Test
    fun `holding signs accept every XML boolean spelling and surrounding whitespace`() {
        mapOf("true" to "9875000.00", "1" to "9875000.00", "false" to "-9875000.00", "0" to "-9875000.00")
            .forEach { (sign, expected) ->
                val xml = fixture.replaceFirst("<Sgn>true</Sgn>", "<Sgn> $sign </Sgn>")
                assertThat(validator.validate(xml)).isEqualTo(Iso20022ValidationResult.Valid)
                assertThat(reader.read(xml).holdings.first().holdingValue).isEqualByComparingTo(expected)
            }
    }

    @Test
    fun `an absent holding sign retains the positive default`() {
        val xml = fixture.replaceFirst("<Sgn>true</Sgn>", "")
        assertThat(reader.read(xml).holdings.first().holdingValue).isEqualByComparingTo("9875000.00")
    }

    @Test
    fun `a present blank or invalid holding sign is refused`() {
        listOf("", " ", "yes", "TRUE").forEach { sign ->
            assertRefused(fixture.replaceFirst("<Sgn>true</Sgn>", "<Sgn>$sign</Sgn>"), "boolean")
        }
    }

    @Test
    fun `a negative holding amount is refused before applying either sign`() {
        listOf("true", "false", "1", "0").forEach { sign ->
            val xml = fixture.replaceFirst("<Amt Ccy=\"CZK\">9875000.00</Amt>", "<Amt Ccy=\"CZK\">-9875000.00</Amt>")
                .replaceFirst("<Sgn>true</Sgn>", "<Sgn>$sign</Sgn>")
            assertRefused(xml, "negative")
        }
    }

    @Test
    fun `numeric last-page indicators preserve single-page enforcement`() {
        val complete = fixture.replace("<LastPgInd>true</LastPgInd>", "<LastPgInd> 1 </LastPgInd>")
        assertThat(validator.validate(complete)).isEqualTo(Iso20022ValidationResult.Valid)
        assertThat(reader.read(complete).holdings).hasSize(4)
        assertRefused(fixture.replace("<LastPgInd>true</LastPgInd>", "<LastPgInd>0</LastPgInd>"), "page")
    }

    @Test
    fun `a blank or invalid last-page indicator is refused`() {
        listOf("", " ", "yes", "TRUE").forEach { last ->
            assertRefused(fixture.replace("<LastPgInd>true</LastPgInd>", "<LastPgInd>$last</LastPgInd>"), "boolean")
        }
    }

    @Test
    fun `DtTm contributes its date as written`() {
        val xml = fixture.replace("<Dt>2026-12-31</Dt>", "<DtTm>2026-12-31T23:30:00-05:00</DtTm>")
        assertThat(reader.read(xml).statementDate).isEqualTo(LocalDate.of(2026, 12, 31))
    }

    @Test
    fun `a delta statement is refused`() {
        assertRefused(fixture.replace("<Cd>COMP</Cd>", "<Cd>DELT</Cd>"), "COMP")
    }

    @Test
    fun `one page of a paginated report is refused`() {
        assertRefused(fixture.replace("<LastPgInd>true</LastPgInd>", "<LastPgInd>false</LastPgInd>"), "page")
    }

    @Test
    fun `a balance without an ISIN is refused`() {
        assertRefused(fixture.replaceFirst("<ISIN>CZ0001005037</ISIN>", ""), "ISIN")
    }

    @Test
    fun `the same ISIN twice is refused`() {
        assertRefused(fixture.replace("CZ0001006266", "CZ0001005037"), "more than once")
    }

    @Test
    fun `a balance without a quantity is refused`() {
        assertRefused(fixture.replaceFirst("<FaceAmt>10000000</FaceAmt>", ""), "quantity")
    }

    @Test
    fun `a missing safekeeping account is refused`() {
        assertRefused(fixture.replace("<Id>PSCO-OWN-0001</Id>", ""), "SfkpgAcct")
    }

    @Test
    fun `malformed XML, dates and numbers are parse exceptions (400), never other errors`() {
        assertRefused("<Document", "well-formed")
        assertRefused(fixture.replace("2026-12-31", "2026-13-31"), "date")
        assertRefused(fixture.replace("<Unit>12000</Unit>", "<Unit>12x</Unit>"), "number")
        assertThat(Semt002ParseException("x")).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a DOCTYPE is refused (XXE)`() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]>""" +
            fixture.substringAfter("?>")
        assertThatThrownBy { reader.read(xxe) }.isInstanceOf(Semt002ParseException::class.java)
    }

    private fun assertRefused(xml: String, fragment: String) {
        assertThatThrownBy { reader.read(xml) }
            .isInstanceOf(Semt002ParseException::class.java)
            .hasMessageContaining(fragment)
    }

    @Test
    fun `standalone read preserves choice priority and ignores nested or repeated sections`() {
        val changed = fixture.replace("<Cd>COMP</Cd>", "<Prtry>DELT</Prtry><Cd>COMP</Cd>")
            .replace("<Unit>12000</Unit>", "<FaceAmt>1</FaceAmt><Unit>12000</Unit><Unit>2</Unit>")
            .replace("<FinInstrmId>", "<Other><FinInstrmId><ISIN>ignored</ISIN></FinInstrmId></Other><FinInstrmId>")
            .replace("</SctiesBalCtdyRpt>", "</SctiesBalCtdyRpt><SctiesBalCtdyRpt><BalForAcct/></SctiesBalCtdyRpt>")
        assertThat(reader.read(changed)).isEqualTo(reader.read(fixture))
    }

    @Test
    fun `standalone read checks malformed tail before an invalid quantity`() {
        val bad = fixture.replace("<Unit>12000</Unit>", "<Unit>bad</Unit>")
        assertThatThrownBy { reader.read(bad) }.hasMessageContaining("invalid number")
        assertThatThrownBy { reader.read(bad + "<extra/>") }.hasMessageContaining("well-formed XML")
    }
}

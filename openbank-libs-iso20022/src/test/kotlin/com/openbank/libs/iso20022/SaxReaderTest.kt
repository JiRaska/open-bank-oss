// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class SaxReaderTest {
    private val reader = Pacs008Reader()
    private val xml = requireNotNull(javaClass.getResource("/iso20022/golden/pacs008-sct-inst.xml")).readText()

    @Test
    fun `validated transfer preserves repeated service levels and rejects a second transaction`() {
        val multiple = xml.replace("<SvcLvl>", "<SvcLvl><Cd>TEST</Cd></SvcLvl><SvcLvl>")
        val parsed = reader.validateAndRead(multiple)
        assertThat(parsed).isEqualTo(reader.read(multiple))
        assertThat(parsed.serviceLevelCodes).containsExactly("TEST", "SEPA")
        assertThat(parsed.isInstant).isTrue()
        val batch = multiple.replace(Regex("(?s)<CdtTrfTxInf>.*?</CdtTrfTxInf>")) { it.value.repeat(2) }
        assertThatThrownBy { reader.validateAndRead(batch) }
            .isInstanceOf(Pacs008ParseException::class.java)
            .hasMessageContaining("exactly one")
        assertThat(reader.validateAndRead(xml).serviceLevelCodes).containsExactly("SEPA")
    }

    @Test
    fun `validated read checks the whole document and recovers after failure`() {
        val invalid = xml.replace("OB-MSG-0001", "x".repeat(36))
        assertThat(reader.read(invalid).messageId).hasSize(36)
        val badInputs = listOf(
            invalid,
            xml + "<extra/>",
            xml.replace("<Document", "<!DOCTYPE Document><Document"),
            xml.replace("12.34", "0.00"),
            xml.replace("<NbOfTxs>1", "<NbOfTxs>2"),
        )
        for (bad in badInputs) {
            assertThatThrownBy { reader.validateAndRead(bad) }.isInstanceOf(Pacs008ParseException::class.java)
            assertThat(reader.validateAndRead(xml)).isEqualTo(reader.read(xml))
        }
    }

    @Test
    fun `shared validated reader isolates callers and preserves split text`() {
        val names = (1..32).map { "Čáp & Co $it" }
        Executors.newFixedThreadPool(4).use { pool ->
            val jobs = names.map { name ->
                Callable {
                    val split = xml.replace("Bob Creditor", "<![CDATA[$name]]><!--end-->")
                    reader.validateAndRead(split).creditorName
                }
            }
            assertThat(pool.invokeAll(jobs).map { it.get() }).containsExactlyElementsOf(names)
        }
    }

    @Test
    fun `text survives comments CDATA escaped characters and adjacent fields`() {
        val split = xml.replace("Bob Creditor", "  Č<!--ignored--><![CDATA[áp]]> &amp; Co  ")
        assertThat(reader.read(split)).isEqualTo(reader.read(xml).copy(creditorName = "Čáp & Co"))
    }

    @Test
    fun `only an unqualified currency attribute is accepted`() {
        val qualified = xml.replace("Ccy=", "xmlns:x=\"urn:test\" x:Ccy=")
        assertThatThrownBy { reader.read(qualified) }
            .isInstanceOf(Pacs008ParseException::class.java)
            .hasMessageContaining("Ccy")
    }

    @Test
    fun `a complete transaction does not hide a malformed tail or poison the next read`() {
        assertThatThrownBy { reader.read(xml + "<extra/>") }.isInstanceOf(Pacs008ParseException::class.java)
        assertThat(reader.read(xml).isInstant).isTrue()
    }

    @Test
    fun `shared reader keeps concurrent documents isolated`() {
        val names = (1..32).map { "Creditor $it" }
        Executors.newFixedThreadPool(4).use { pool ->
            val jobs = names.map { name ->
                Callable { reader.read(xml.replace("Bob Creditor", name)).creditorName }
            }
            assertThat(pool.invokeAll(jobs).map { it.get() }).containsExactlyElementsOf(names)
        }
    }

    @Test
    fun `nested text contributes to both selected fields and later duplicates do not replace them`() {
        val nested = xml.replace("E2E-0001", "A<TxId>B</TxId><x xmlns='urn:test'>C</x>D")
        val transfer = reader.read(nested)
        assertThat(transfer.endToEndId).isEqualTo("ABCD")
        assertThat(transfer.transactionId).isEqualTo("B")
    }

    @Test
    fun `only the first payment type contributes its direct codes`() {
        val modified = xml.replace("<PmtTpInf>", "<PmtTpInf><SvcLvl><Other><Cd>X</Cd></Other></SvcLvl>")
            .replace("</SvcLvl>", "<Cd>Y</Cd><Cd>Z</Cd></SvcLvl>")
            .replace("</PmtTpInf>", "</PmtTpInf><PmtTpInf><SvcLvl><Cd>W</Cd></SvcLvl></PmtTpInf>")
        assertThat(reader.read(modified).serviceLevelCodes).containsExactly("Y", "SEPA")
    }

    @Test
    fun `standalone parser reuse across readers never inherits schema checks or partial data`() {
        val extra = xml.replace("</Document>", "<Extra/></Document>")
        val expected = reader.read(xml)
        val invalid = xml.replace("<Document", "<!DOCTYPE Document><Document")
        repeat(12) {
            assertThatThrownBy { Pacs008Reader().read(invalid) }.isInstanceOf(Pacs008ParseException::class.java)
            assertThatThrownBy { reader.validateAndRead(extra) }.isInstanceOf(Pacs008ParseException::class.java)
            assertThat(Pacs008Reader().read(extra)).isEqualTo(expected)
            assertThat(reader.validateAndRead(xml)).isEqualTo(expected)
        }
    }
}

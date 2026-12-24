// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.iso20022

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.time.OffsetDateTime

/** One transaction per message, and a positive amount within the ISO 20022 limits. */
class SingleTransactionGuardTest {

    enum class Message(
        val txElement: String,
        val amountElement: String?,
        val read: (String) -> Any,
        val failure: Class<out RuntimeException>,
        val sample: () -> String,
    ) {
        PACS_002(
            "TxInfAndSts",
            null,
            { Pacs002Reader().read(it) },
            Pacs002ParseException::class.java,
            {
                Pacs002Builder().build(
                    PaymentStatusReport("STS-1", WHEN, "E2E-1", "TX-1", PaymentStatus.ACSC),
                )
            },
        ),
        PACS_004(
            "TxInf",
            "RtrdIntrBkSttlmAmt",
            { Pacs004Reader().read(it) },
            Pacs004ParseException::class.java,
            {
                Pacs004Builder().build(
                    PaymentReturn(
                        "RTR-1", WHEN, SettlementMethod.CLRG, "R-1", "E2E-1", "TX-1",
                        BigDecimal("12.34"), "EUR", "AC04",
                    ),
                )
            },
        ),
        PACS_008(
            "CdtTrfTxInf",
            "IntrBkSttlmAmt",
            { Pacs008Reader().read(it) },
            Pacs008ParseException::class.java,
            {
                Pacs008Builder().build(
                    CreditTransferInstruction(
                        messageId = "MSG-1",
                        creationDateTime = WHEN,
                        interbankSettlementDate = WHEN,
                        endToEndId = "E2E-1",
                        transactionId = "TX-1",
                        amount = BigDecimal("12.34"),
                        currency = "EUR",
                        chargeBearer = ChargeBearer.SLEV,
                        settlementMethod = SettlementMethod.CLRG,
                        debtorName = "Test Debtor",
                        debtorIban = "DE89370400440532013000",
                        debtorAgentBic = "COBADEFFXXX",
                        creditorAgentBic = "BNPAFRPPXXX",
                        creditorName = "Test Creditor",
                        creditorIban = "FR1420041010050500013M02606",
                        remittanceInfo = null,
                    ),
                )
            },
        ),
        PACS_009(
            "CdtTrfTxInf",
            "IntrBkSttlmAmt",
            { Pacs009Reader().read(it) },
            Pacs009ParseException::class.java,
            {
                """<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.009.001.08"><FICdtTrf>
                <GrpHdr><MsgId>M1</MsgId><NbOfTxs>1</NbOfTxs><SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf></GrpHdr>
                <CdtTrfTxInf><PmtId><EndToEndId>E2E-1</EndToEndId></PmtId>
                <IntrBkSttlmAmt Ccy="EUR">12.34</IntrBkSttlmAmt>
                <InstgAgt><FinInstnId><BICFI>COBADEFFXXX</BICFI></FinInstnId></InstgAgt>
                <InstdAgt><FinInstnId><BICFI>BNPAFRPPXXX</BICFI></FinInstnId></InstdAgt>
                <Cdtr><FinInstnId><BICFI>BNPAFRPPXXX</BICFI></FinInstnId></Cdtr>
                </CdtTrfTxInf></FICdtTrf></Document>"""
            },
        ),
    }

    @ParameterizedTest
    @EnumSource(Message::class)
    fun `reads the single-transaction sample`(message: Message) {
        message.read(message.sample())
    }

    @ParameterizedTest
    @EnumSource(Message::class)
    fun `refuses a second transaction`(message: Message) {
        val xml = message.sample()
        val tx = Regex("<${message.txElement}>.*?</${message.txElement}>", RegexOption.DOT_MATCHES_ALL)
            .find(xml)!!.value
        assertRefused(message, xml.replace(tx, tx + tx))
    }

    @ParameterizedTest
    @EnumSource(Message::class)
    fun `refuses a second transaction in another namespace`(message: Message) {
        val xml = message.sample()
        val end = "</${message.txElement}>"
        assertRefused(message, xml.replace(end, "$end<x:${message.txElement} xmlns:x=\"urn:example:other\"/>"))
    }

    @ParameterizedTest
    @EnumSource(Message::class)
    fun `refuses a transaction in a second message container`(message: Message) {
        val container = "<x:Container xmlns:x=\"urn:example:other\"><x:${message.txElement}/></x:Container>"
        assertRefused(message, message.sample().replace("</Document>", "$container</Document>"))
    }

    @ParameterizedTest
    @EnumSource(Message::class)
    fun `refuses a transaction nested in an extension element`(message: Message) {
        val end = "</${message.txElement}>"
        val extension = "<SplmtryData><x:${message.txElement} xmlns:x=\"urn:example:other\"/></SplmtryData>"
        assertRefused(message, message.sample().replace(end, "$end$extension"))
    }

    @ParameterizedTest
    @EnumSource(Message::class)
    fun `accepts ordinary extension elements`(message: Message) {
        val end = "</${message.txElement}>"
        val extension = "<SplmtryData><Envlp><x:Note xmlns:x=\"urn:example:other\">n</x:Note></Envlp></SplmtryData>"
        val xml = message.sample().replace(end, "$extension$end$extension")
        assertThat(xml).contains(extension)
        message.read(xml)
    }

    @ParameterizedTest
    @EnumSource(Message::class, names = ["PACS_004", "PACS_008", "PACS_009"])
    fun `accepts a transaction count of one written with leading zeros`(message: Message) {
        for (count in listOf("01", "000000000000001")) {
            message.read(message.sample().replace("<NbOfTxs>1</NbOfTxs>", "<NbOfTxs>$count</NbOfTxs>"))
        }
    }

    @ParameterizedTest
    @EnumSource(Message::class, names = ["PACS_004", "PACS_008", "PACS_009"])
    fun `refuses a declared transaction count other than one`(message: Message) {
        val xml = message.sample()
        for (count in listOf("0", "2", "", "one", "+1", "0000000000000001")) {
            assertRefused(message, xml.replace("<NbOfTxs>1</NbOfTxs>", "<NbOfTxs>$count</NbOfTxs>"))
        }
    }

    @ParameterizedTest
    @EnumSource(Message::class, names = ["PACS_004", "PACS_008", "PACS_009"])
    fun `accepts an absent transaction count`(message: Message) {
        message.read(message.sample().replace("<NbOfTxs>1</NbOfTxs>", ""))
    }

    @ParameterizedTest
    @MethodSource("refusedAmounts")
    fun `refuses an amount outside the ISO limits`(message: Message, amount: String) {
        assertRefused(message, withAmount(message, amount))
    }

    @ParameterizedTest
    @CsvSource(
        "PACS_004, 0.00001",
        "PACS_004, 1234567890123.45678",
        "PACS_004, 100",
        "PACS_008, 123456789012345678",
        "PACS_008, 12.340000",
        "PACS_009, 0012.34",
    )
    fun `accepts an amount within the ISO limits`(message: Message, amount: String) {
        message.read(withAmount(message, amount))
    }

    private fun withAmount(message: Message, amount: String): String {
        val element = message.amountElement!!
        val xml = message.sample().replace(Regex("(<$element [^>]*>)[^<]*"), "$1$amount")
        assertThat(xml).contains(">$amount</$element>")
        return xml
    }

    private fun assertRefused(message: Message, xml: String) {
        assertThatThrownBy { message.read(xml) }.isInstanceOf(message.failure)
    }

    companion object {
        private val WHEN: OffsetDateTime = OffsetDateTime.parse("2026-01-01T12:00:00Z")

        @JvmStatic
        fun refusedAmounts(): List<Arguments> = listOf(Message.PACS_004, Message.PACS_008, Message.PACS_009)
            .flatMap { message ->
                listOf(
                    "0",
                    "0.00",
                    "-1.00",
                    "1e3",
                    "1E-2",
                    "0.000001",
                    "1234567890123456789",
                    "12345678901234.56789",
                    "",
                ).map { Arguments.of(message, it) }
            }
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.legalprocess.TestPki
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.Optional

class DeliveryAssessorTest {
    @Test
    fun `parses delivery and acceptance times and checks the message id`() {
        val xml = TestPki.deliveryXml("77", 6, "2026-03-02T09:15:00.000+01:00", "2026-03-03T10:00:00+01:00")
        val info = IsdsDeliveryInfoParser.parse(xml, "77")!!
        assertEquals(6, info.messageStatus)
        assertEquals(Instant.parse("2026-03-02T08:15:00Z"), info.deliveryTime)
        assertEquals(Instant.parse("2026-03-03T09:00:00Z"), info.acceptanceTime)
        assertNull(IsdsDeliveryInfoParser.parse(xml, "78"), "a delivery info for another message is rejected")
    }

    @Test
    fun `delivered to the box but not accepted is pending with the projected fiction date`() {
        val a = DeliveryAssessor.assess(IsdsDeliveryInfo(4, Instant.parse("2026-03-02T23:30:00Z"), null))
        assertEquals(DeliveryBasis.PENDING, a.basis)
        assertFalse(a.final)
        // 23:30Z is 00:30 on 3 March in Prague: the 10 days count from Prague's calendar day.
        assertEquals(LocalDate.parse("2026-03-13"), a.fictionDate)
        assertNull(a.legalDeliveryDate)
    }

    @Test
    fun `fiction status takes the tenth day`() {
        val a = DeliveryAssessor.assess(IsdsDeliveryInfo(5, Instant.parse("2026-03-02T09:00:00Z"), null))
        assertEquals(DeliveryBasis.FICTION, a.basis)
        assertTrue(a.final)
        assertEquals(LocalDate.parse("2026-03-12"), a.legalDeliveryDate)
    }

    @Test
    fun `fiction without any date keeps tracking instead of finalising undated`() {
        val a = DeliveryAssessor.assess(IsdsDeliveryInfo(5, null, null))
        assertEquals(DeliveryBasis.FICTION, a.basis)
        assertFalse(a.final)
    }

    @Test
    fun `a dmDelivery nested below the response is ignored`() {
        val nested = (
            "<q:GetDeliveryInfoResponse xmlns:q=\"http://isds.czechpoint.cz/v20/delivery\">" +
                "<q:wrapper>" + String(TestPki.deliveryXml("77", 6, null, null)).substringAfter("?>") + "</q:wrapper>" +
                "</q:GetDeliveryInfoResponse>"
            ).toByteArray()
        assertNull(IsdsDeliveryInfoParser.parse(nested, "77"))
    }

    @Test
    fun `login acceptance before the fiction date is the legal delivery date`() {
        val a = DeliveryAssessor.assess(
            IsdsDeliveryInfo(6, Instant.parse("2026-03-02T09:00:00Z"), Instant.parse("2026-03-04T08:00:00Z")),
        )
        assertEquals(DeliveryBasis.ACCEPTED, a.basis)
        assertEquals(LocalDate.parse("2026-03-04"), a.legalDeliveryDate)
    }

    @Test
    fun `undeliverable is final without a date`() {
        val a = DeliveryAssessor.assess(IsdsDeliveryInfo(8, null, null))
        assertEquals(DeliveryBasis.UNDELIVERABLE, a.basis)
        assertTrue(a.final)
    }

    @Test
    fun `production requires the explicit switch and certificate login`() {
        val prod = IsdsSoapDownloads.Environment.PRODUCTION
        fun settings(
            enabled: Boolean,
            mode: IsdsAuthMode,
            mailbox: String = "bank-main",
            anchors: Boolean = true,
            pins: Boolean = true,
        ) = IsdsPollSettings.validate(
            prod,
            enabled,
            Optional.of(mailbox),
            Optional.of("2026-01-01T00:00:00Z"),
            mode,
            Optional.of("c2VjcmV0"),
            Optional.of("/keystore.p12"),
            anchors,
            pins,
        )
        assertThrows(IllegalArgumentException::class.java) { settings(false, IsdsAuthMode.CERTIFICATE) }
        assertThrows(IllegalArgumentException::class.java) { settings(true, IsdsAuthMode.BASIC) }
        assertThrows(IllegalArgumentException::class.java) { settings(true, IsdsAuthMode.CERTIFICATE, "test-box") }
        assertEquals(prod, settings(true, IsdsAuthMode.CERTIFICATE).environment)
    }

    @Test
    fun `production refuses to boot without trust anchors`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            productionSettings(anchors = false, pins = true)
        }
        assertTrue(failure.message!!.contains("trust-anchors"), failure.message)
    }

    @Test
    fun `production refuses to boot without signer pins even with trust anchors`() {
        // Anchors alone would accept any certificate the anchor CA issued as an ISDS signer.
        val failure = assertThrows(IllegalArgumentException::class.java) {
            productionSettings(anchors = true, pins = false)
        }
        assertTrue(failure.message!!.contains("signer-fingerprints"), failure.message)
    }

    private fun productionSettings(anchors: Boolean, pins: Boolean) = IsdsPollSettings.validate(
        IsdsSoapDownloads.Environment.PRODUCTION,
        true,
        Optional.of("bank-main"),
        Optional.of("2026-01-01T00:00:00Z"),
        IsdsAuthMode.CERTIFICATE,
        Optional.empty(),
        Optional.of("/keystore.p12"),
        anchors,
        pins,
    )

    @Test
    fun `public test keeps the test- prefix and needs a secret`() {
        val test = IsdsSoapDownloads.Environment.PUBLIC_TEST
        fun settings(mailbox: String, basic: Optional<String>) = IsdsPollSettings.validate(
            test,
            false,
            Optional.of(mailbox),
            Optional.of("2026-01-01T00:00:00Z"),
            IsdsAuthMode.BASIC,
            basic,
            Optional.empty(),
            trustAnchorsConfigured = false,
            signerPinsConfigured = false,
        )
        assertThrows(IllegalArgumentException::class.java) { settings("bank-main", Optional.of("x")) }
        assertThrows(IllegalArgumentException::class.java) { settings("test-box", Optional.empty()) }
        assertEquals("test-box", settings("test-box", Optional.of("x")).mailbox)
    }
}

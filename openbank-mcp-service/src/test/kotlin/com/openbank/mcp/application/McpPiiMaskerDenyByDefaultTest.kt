// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.application

import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * #16620 review: the masker is deny-by-default. Each case here passed VERBATIM under the previous
 * allow-by-default policy (an unknown string field, or a non-text scalar, fell through unchanged).
 */
class McpPiiMaskerDenyByDefaultTest {

    private val mapper = ObjectMapper()
    private val masker = McpPiiMasker(mapper)

    private fun mask(json: String) = masker.mask(mapper.readTree(json))

    @Test
    fun `a numeric account number keeps only its tail`() {
        val out = mask("""{"accountNumber":19200014539,"creditorAccountNumber":1920001453}""")

        assertEquals("****4539", out.path("accountNumber").asText())
        // A person-qualified account number is redacted whole: the REDACTED words are checked first.
        assertEquals("***", out.path("creditorAccountNumber").asText())
    }

    @Test
    fun `a numeric or boolean value under a PII key is redacted`() {
        val out = mask("""{"taxId":8001011234,"phone":777000111,"holderName":true}""")

        assertEquals("***", out.path("taxId").asText())
        assertEquals("***", out.path("phone").asText())
        assertEquals("***", out.path("holderName").asText())
    }

    @Test
    fun `a string in a field nobody allow-listed is redacted`() {
        val out = mask(
            """{"contactHint":"Petr Vzorek","statementLabel":"Jana Testova rent","endToEndId":"call 777000111"}""",
        )

        assertEquals("***", out.path("contactHint").asText())
        assertEquals("***", out.path("statementLabel").asText())
        assertEquals("***", out.path("endToEndId").asText())
    }

    @Test
    fun `an allow-listed field passes only in its own shape`() {
        val out = mask(
            """{"status":"Jana Testova","currency":"Kč","bookingDate":"yesterday at Petr's","amount":"call me"}""",
        )

        listOf("status", "currency", "bookingDate", "amount").forEach {
            assertEquals("***", out.path(it).asText(), "$it passed a non-conforming value: $out")
        }
    }

    @Test
    fun `a Czech payment symbol passes only as 1-10 digits`() {
        val out = mask(
            """{"variableSymbol":"1102","constantSymbol":"0308","specificSymbol":"1234567890",""" +
                """"debtorNote":"x","variableSymbol2":"1","payment":{"variableSymbol":"call Jana 777000111"}}""",
        )

        assertEquals("1102", out.path("variableSymbol").asText())
        assertEquals("0308", out.path("constantSymbol").asText())
        assertEquals("1234567890", out.path("specificSymbol").asText())
        assertEquals("***", out.path("payment").path("variableSymbol").asText())
        assertEquals("***", mask("""{"variableSymbol":"12345678901"}""").path("variableSymbol").asText())
    }

    @Test
    fun `a BBAN is masked whole and an IBAN keeps its tail`() {
        val out = mask("""{"iban":"CZ6508000000192000145399","bban":"08000000192000145399"}""")

        assertEquals("****5399", out.path("iban").asText())
        assertEquals("***", out.path("bban").asText())
    }

    @Test
    fun `a number or boolean in a field nobody allow-listed is redacted`() {
        val out = mask("""{"personalNumber":8001011234,"account_number":19200014539,"loyaltyPoints":5,"vip":true}""")

        assertEquals("***", out.path("personalNumber").asText())
        assertEquals("****4539", out.path("account_number").asText())
        assertEquals("***", out.path("loyaltyPoints").asText())
        assertEquals("***", out.path("vip").asText())
    }

    @Test
    fun `an object key that is itself data is dropped and its value masked`() {
        val out = mask("""{"byPayee":{"Jana Testova":"12.00","CZ6508000000192000145399":"3.00","status":"BOOKED"}}""")
        val byPayee = out.path("byPayee")

        assertEquals(setOf("redacted-1", "redacted-2", "status"), byPayee.fieldNames().asSequence().toSet())
        assertEquals("***", byPayee.path("redacted-1").asText())
        assertEquals("BOOKED", byPayee.path("status").asText())
        assertTrue(!out.toString().contains("Jana") && !out.toString().contains("CZ65"), "a key leaked: $out")
    }

    @Test
    fun `a company field is not an account number and leaks no tail`() {
        assertEquals("***", mask("""{"company":"Acme Holdings"}""").path("company").asText())
    }

    @Test
    fun `token-shaped personal data is refused by the code shapes`() {
        val out = mask(
            """{"status":"Jana.Testova","type":"JanaTestova","reason":"CALL_777000111",""" +
                """"nextCursor":"800101/1234xyz",""" +
                """"referenceNumber":"Jana","grantee":"Jana Testova"}""",
        )

        listOf("status", "type", "reason", "nextCursor", "referenceNumber", "grantee").forEach {
            assertEquals("***", out.path(it).asText(), "$it passed personal-looking data: $out")
        }
    }

    @Test
    fun `structured non-PII fields still render`() {
        val out = mask(
            """
            {"id":"7a2e3f40-5b6c-4d7e-8f90-0a1b2c3d4e5f","amount":"-412.50","bookedAmount":15000.25,
             "currency":"CZK","bookingDate":"2026-11-02","completedAt":"2026-11-02T10:15:30.123Z",
             "status":"BOOKED","creditDebit":"DBIT","merchantCategory":"5411","referenceNumber":"RF18539007547034",
             "scopes":["ACCOUNTS_READ"],"valid":true,"pagination":{"limit":5,"hasNextPage":false,"nextCursor":"eyJ0IjoxfQ=="}}
            """.trimIndent(),
        )

        assertEquals("-412.50", out.path("amount").asText())
        assertEquals(15000.25, out.path("bookedAmount").asDouble())
        assertEquals("CZK", out.path("currency").asText())
        assertEquals("2026-11-02", out.path("bookingDate").asText())
        assertEquals("2026-11-02T10:15:30.123Z", out.path("completedAt").asText())
        assertEquals("BOOKED", out.path("status").asText())
        assertEquals("DBIT", out.path("creditDebit").asText())
        assertEquals("5411", out.path("merchantCategory").asText())
        assertEquals("RF18539007547034", out.path("referenceNumber").asText())
        assertEquals("ACCOUNTS_READ", out.path("scopes").path(0).asText())
        assertTrue(out.path("valid").booleanValue())
        assertEquals("eyJ0IjoxfQ==", out.path("pagination").path("nextCursor").asText())
        assertEquals("7a2e3f40-5b6c-4d7e-8f90-0a1b2c3d4e5f", out.path("id").asText())
    }
}

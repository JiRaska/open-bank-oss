// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper

/**
 * #16620 review: the masker is deny-by-default. Each case here passed VERBATIM under the previous
 * allow-by-default policy (an unknown string field, or a non-text scalar, fell through unchanged).
 */
class McpPiiMaskerDenyByDefaultTest {

    private val mapper = ObjectMapper()
    private val masker = McpPiiMasker(mapper)

    private fun mask(json: String) = masker.mask(mapper.readTree(json))

    /** Unknown keys are renamed `redacted-N`; this reads the values that survived under them. */
    private fun redactedValues(node: tools.jackson.databind.JsonNode): List<String> =
        node.properties().filter { it.key.startsWith("redacted-") }.map { it.value.asText() }

    @Test
    fun `a numeric account number keeps only its tail`() {
        val out = mask("""{"accountNumber":19200014539,"creditorAccountNumber":1920001453}""")

        assertEquals("****4539", out.path("accountNumber").asText())
        // A person-qualified account number is redacted whole: the REDACTED words are checked first.
        assertEquals("***", out.path("creditorAccountNumber").asText())
    }

    @Test
    fun `a numeric or boolean value under a known PII key is redacted`() {
        val out = mask("""{"debtorName":8001011234,"holderName":true,"description":777000111}""")

        listOf("debtorName", "holderName", "description").forEach { assertEquals("***", out.path(it).asText(), it) }
    }

    @Test
    fun `unexpected structured values under redacted fields are masked before traversal`() {
        val out = mask(
            """{"detail":{"amount":"12.00"},"CREDITOR_NAME":[{"status":"BOOKED"}],""" +
                """"accountNumber":[1],"entries":[{"amount":"4.00"}],""" +
                """"activeByScope":{"MARKETING_COMMS_EMAIL":3}}""",
        )

        listOf("detail", "creditorName", "accountNumber").forEach {
            assertEquals("***", out.path(it).asText(), it)
        }
        assertEquals("4.00", out.path("entries").path(0).path("amount").asText())
        assertEquals(3, out.path("activeByScope").path("MARKETING_COMMS_EMAIL").asInt())
    }

    @Test
    fun `UUID strings pass only on declared identifier fields`() {
        val id = "7a2e3f40-5b6c-4d7e-8f90-0a1b2c3d4e5f"
        val out = mask("""{"accountId":"$id","summary":"$id","status":"$id"}""")

        assertEquals(id, out.path("accountId").asText())
        assertEquals("***", out.path("summary").asText())
        assertEquals("***", out.path("status").asText())
    }

    @Test
    fun `a field nobody listed loses its key and its value, whatever its type`() {
        val out = mask(
            """{"contactHint":"Petr Vzorek","personalNumber":8001011234,"loyaltyPoints":5,"vip":true,""" +
                """"account_number":19200014539}""",
        )

        assertEquals(listOf("***", "***", "***", "***"), redactedValues(out))
        assertEquals(
            "****4539",
            out.path("accountNumber").asText(),
            "a snake_case known key matches, emitted canonically",
        )
        assertTrue(listOf("Petr", "8001011234", "contactHint", "personalNumber").none { it in out.toString() }, "$out")
    }

    @Test
    fun `a known string field is masked unless allow-listed in its shape`() {
        val out = mask("""{"statementLabel":"Jana Testova rent","endToEndId":"call 777000111","company":"x"}""")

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
    fun `an object key that is itself data is dropped, an identifier-shaped surname included`() {
        val out =
            mask(
                """{"data":{"Jana Testova":"12.00","Novak":"1.00","CZ6508000000192000145399":"3.00","status":"BOOKED"}}""",
            )
        val data = out.path("data")

        assertEquals(
            setOf("redacted-1", "redacted-2", "redacted-3", "status"),
            data.properties().map {
                it.key
            }.asSequence().toSet(),
        )
        assertEquals("BOOKED", data.path("status").asText())
        assertTrue(listOf("Jana", "Novak", "CZ65").none { it in out.toString() }, "a key leaked: $out")
    }

    @Test
    fun `the one dynamic map keeps only consent-service's marketing scopes, and only at its root path`() {
        val out = mask(
            """{"activeByScope":{"MARKETING_COMMS_EMAIL":3,"JANA_NOVAKOVA":1,"Novak":1},""" +
                """"data":{"activeByScope":{"MARKETING_COMMS_PUSH":2}}}""",
        )

        assertEquals(3, out.path("activeByScope").path("MARKETING_COMMS_EMAIL").asInt())
        // An UPPER_SNAKE key outside the scope vocabulary, and the same field name at another path.
        assertTrue(listOf("JANA_NOVAKOVA", "Novak", "MARKETING_COMMS_PUSH").none { it in out.toString() }, "$out")
    }

    @Test
    fun `everything under an unknown key is masked, known-looking children and UUIDs included`() {
        val out = mask(
            """{"zz":{"amount":"12.00","id":"7a2e3f40-5b6c-4d7e-8f90-0a1b2c3d4e5f","n":[1,{"status":"BOOKED"}]}}""",
        )

        assertEquals(
            """{"redacted-1":{"redacted-1":"***","redacted-2":"***","redacted-3":["***",{"redacted-1":"***"}]}}""",
            out.toString(),
        )
    }

    @Test
    fun `a number passes only on an exact numeric field name`() {
        val out = mask("""{"bookedAmount":10.5,"amount":3,"shadowAmount":777000111}""")

        assertEquals(10.5, out.path("bookedAmount").asDouble())
        assertEquals(3, out.path("amount").asInt())
        assertEquals(listOf("***"), redactedValues(out), "a *Amount suffix is not an allow-list entry: $out")
    }

    @Test
    fun `the digit branch of a reference number and a grantee refuse phone-length runs`() {
        val out = mask("""{"referenceNumber":"777000111","grantee":"party777000111:marketing"}""")

        assertEquals("***", out.path("referenceNumber").asText())
        assertEquals("***", out.path("grantee").asText())
        assertEquals("1102", mask("""{"referenceNumber":"1102"}""").path("referenceNumber").asText())
        assertEquals(
            "RF18539007547034",
            mask("""{"referenceNumber":"RF18539007547034"}""").path("referenceNumber").asText(),
        )
    }

    @Test
    fun `a kept key is emitted in its canonical spelling, never the caller's`() {
        val out = mask("""{"Booking_Date":"2026-11-02","STATUS":"BOOKED","activebyscope":{"MARKETING_COMMS_PUSH":1}}""")

        assertEquals(
            setOf("bookingDate", "status", "activeByScope"),
            out.properties().map {
                it.key
            }.asSequence().toSet(),
        )
        assertEquals("2026-11-02", out.path("bookingDate").asText())
    }

    @Test
    fun `a key with a non-ASCII character is unknown even if case mapping makes it look known`() {
        // U+0130 lower-cases to `i` + a combining mark; U+212A (KELVIN SIGN) lower-cases to ASCII `k`.
        val out = mask(
            """{"\u0130d":"7a2e3f40-5b6c-4d7e-8f90-0a1b2c3d4e5f","\u0130ban":"CZ6508000000192000145399",""" +
                """"ban\u212AId":{"amount":"1.00"}}""",
        )

        assertEquals(
            setOf("redacted-1", "redacted-2", "redacted-3"),
            out.properties().map {
                it.key
            }.asSequence().toSet(),
        )
        assertEquals("***", out.path("redacted-1").asText(), "the UUID under an unknown key is masked: $out")
        assertEquals("***", out.path("redacted-2").asText())
        assertEquals("***", out.path("redacted-3").path("redacted-1").asText())
    }

    @Test
    fun `an RF reference passes only with a digit body`() {
        assertEquals(
            "RF18539007547034",
            mask("""{"referenceNumber":"RF18539007547034"}""").path("referenceNumber").asText(),
        )
        assertEquals("***", mask("""{"referenceNumber":"RF00JanaTestova"}""").path("referenceNumber").asText())
    }

    @Test
    fun `inside the dynamic map only its vocabulary is a key, not a schema key`() {
        val out = mask("""{"activeByScope":{"iban":1,"MARKETING_COMMS_EMAIL":2}}""")
        val map = out.path("activeByScope")

        assertEquals(setOf("redacted-1", "MARKETING_COMMS_EMAIL"), map.properties().map { it.key }.asSequence().toSet())
        assertEquals("***", map.path("redacted-1").asText())
    }

    @Test
    fun `a number with 9-plus significant or integer digits is masked in every JSON form`() {
        listOf(
            "4.111e15", "4111111111111111.0", "-4111111111111111.5", "-4111111111111111", "92233720368547758070",
            // fraction digits, a fraction written as an exponent, and non-finite floats
            "0.4111111111111111", "4111111111111111e-16", "1e400", "-1e400",
        ).forEach {
            assertEquals("***", mask("""{"version":$it}""").path("version").asText(), "version=$it passed")
        }
        assertEquals("***", mask("""{"version":12345678.9}""").path("version").asText(), "9 significant digits")
        val ordinary = mask("""{"lat":50.08804,"amount":123.45,"limit":5}""")
        assertEquals(50.08804, ordinary.path("lat").asDouble())
        assertEquals(123.45, ordinary.path("amount").asDouble())
        assertEquals(5, ordinary.path("limit").asInt())
    }

    @Test
    fun `a money field keeps an ordinary balance but refuses a long fraction tail`() {
        assertEquals(1234567.89, mask("""{"amount":1234567.89}""").path("amount").asDouble())
        assertEquals(1234567.89, mask("""{"bookedAmount":1234567.8900}""").path("bookedAmount").asDouble())
        assertEquals("***", mask("""{"amount":0.4111111111111111}""").path("amount").asText())
        assertEquals("***", mask("""{"amount":411111111}""").path("amount").asText(), "9+ integer digits")
        // The string form — money's main wire form — runs the same rule.
        assertEquals("***", mask("""{"amount":"4111111111111111"}""").path("amount").asText())
        assertEquals("***", mask("""{"amount":"411111111"}""").path("amount").asText())
        assertEquals("***", mask("""{"availableAmount":"0.4111111111111111"}""").path("availableAmount").asText())
        assertEquals("1234567.89", mask("""{"amount":"1234567.89"}""").path("amount").asText())
    }

    @Test
    fun `a 9-plus digit integer under a numeric field is masked`() {
        val out = mask("""{"version":4111111111111111,"limit":5,"amount":123.45}""")

        assertEquals("***", out.path("version").asText())
        assertEquals(5, out.path("limit").asInt())
        assertEquals(123.45, out.path("amount").asDouble())
    }

    @Test
    fun `a company field is not an account number and leaks no tail`() {
        val out = mask("""{"company":"Acme Holdings"}""")

        assertTrue("ings" !in out.toString() && "Acme" !in out.toString(), "$out")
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
    fun `a Czech payment symbol passes only as 1-10 digits`() {
        val out = mask("""{"variableSymbol":"1102","constantSymbol":"0308","specificSymbol":"1234567890"}""")

        assertEquals("1102", out.path("variableSymbol").asText())
        assertEquals("0308", out.path("constantSymbol").asText())
        assertEquals("1234567890", out.path("specificSymbol").asText())
        assertEquals("***", mask("""{"variableSymbol":"12345678901"}""").path("variableSymbol").asText())
        assertEquals("***", mask("""{"variableSymbol":"call Jana"}""").path("variableSymbol").asText())
    }

    @Test
    fun `a BBAN is masked whole and an IBAN keeps its tail`() {
        val out = mask("""{"iban":"CZ6508000000192000145399","bban":"08000000192000145399"}""")

        assertEquals("****5399", out.path("iban").asText())
        assertEquals("***", out.path("bban").asText())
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

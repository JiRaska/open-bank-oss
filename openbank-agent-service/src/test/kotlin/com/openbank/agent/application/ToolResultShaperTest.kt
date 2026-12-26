// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.agent.application

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class ToolResultShaperTest {

    private val mapper = jacksonObjectMapper()

    private fun transaction(i: Int, amount: String = "100.00") =
        """{"id":"tx-$i","referenceNumber":"TXN-$i","type":"DEBIT","sourceAccountId":"a","targetAccountId":null,""" +
            """"amount":$amount,"currencyCode":"CZK","status":"COMPLETED","description":"Rent $i",""" +
            """"bookingDate":"2026-12-01","initiatedAt":"2026-12-01T10:00:00Z","rail":"CARD",""" +
            """"category":null,"merchant":{"cleanName":"Shop","logoUrl":"https://cdn.openbank.example/x.png"}}"""

    private fun page(count: Int) = (1..count).joinToString(
        ",",
        prefix = """{"data":[""",
        postfix = """],"pagination":{"hasMore":true,"nextCursor":"c1"}}""",
    ) { transaction(it) }

    private fun json(shaped: String) = mapper.readTree(shaped.lineSequence().first())

    @Test
    fun `a projected list keeps the key fields and names the detail tool`() {
        val shaped = ToolResultShaper.shape("list_transactions", page(2), MAX)

        val row = json(shaped)["data"][0]
        assertThat(row.fieldNames().asSequence().toList()).containsExactlyInAnyOrder(
            "id", "type", "sourceAccountId", "targetAccountId", "amount", "currencyCode", "status",
            "description", "bookingDate", "category",
        )
        assertThat(row["targetAccountId"].isNull).isTrue()
        assertThat(json(shaped)["pagination"]["hasMore"].asBoolean()).isTrue()
        assertThat(shaped).endsWith("(key fields only; get_transaction returns the full record)")
    }

    @Test
    fun `amounts survive digit for digit`() {
        val amounts = listOf("100.00", "5000.0", "12345678901234567.89", "0.00000001", "1000000")
        val body = amounts.mapIndexed { i, a -> transaction(i, a) }.joinToString(",", "[", "]")

        val shaped = ToolResultShaper.shape("list_transactions", body, MAX)

        amounts.forEach { assertThat(shaped).contains("\"amount\":$it,") }
    }

    @Test
    fun `an oversized list is cut between rows and says how many are shown`() {
        val shaped = ToolResultShaper.shape("list_transactions", page(40), MAX)

        val body = shaped.lineSequence().first()
        val shown = json(shaped)["data"].size()
        assertThat(shown).isBetween(1, 39)
        assertThat(body.length).isLessThanOrEqualTo(MAX)
        // One more row would not have fitted: the budget is used, not merely respected.
        assertThat(body.length + mapper.writeValueAsString(json(shaped)["data"][0]).length + 2).isGreaterThan(MAX)
        assertThat(shaped).contains("showing the first $shown of 40 returned rows")
        assertThat(json(shaped)["pagination"]["nextCursor"].asText()).isEqualTo("c1")
    }

    @Test
    fun `a list without a projection keeps every field and is still cut between rows`() {
        val body = (1..60).joinToString(",", "[", "]") {
            """{"entryNumber":$it,"lines":[{"debit":1.50}],"x":"yyyyyyyyyy"}"""
        }

        val shaped = ToolResultShaper.shape("list_ledger_journals", body, 1000)

        assertThat(json(shaped)[0].fieldNames().asSequence().toList()).containsExactly("entryNumber", "lines", "x")
        assertThat(shaped).contains("showing the first ${json(shaped).size()} of 60 returned rows")
        assertThat(shaped).doesNotContain("key fields only")
    }

    @Test
    fun `a result that needs no shaping is returned unchanged`() {
        val detail = """{ "id": "tx-1", "amount": 1.10 }"""
        assertThat(ToolResultShaper.shape("get_transaction", detail, MAX)).isEqualTo(detail)
        assertThat(ToolResultShaper.shape("list_transactions", "Tool execution failed: x", MAX))
            .isEqualTo("Tool execution failed: x")
        assertThat(ToolResultShaper.shape("aml_list_cases", "[]", MAX)).isEqualTo("[]")
    }

    @Test
    fun `an unexpected row shape is not projected into empty rows`() {
        val body = """[{"caseRef":"c-1"},{"caseRef":"c-2"}]"""
        assertThat(ToolResultShaper.shape("aml_list_cases", body, MAX)).isEqualTo(body)
    }

    @Test
    fun `text without rows and a single oversized row fall back to a character cut`() {
        val text = "x".repeat(50)
        val row = """[{"entryNumber":"${"y".repeat(50)}"}]"""

        listOf(text, row).forEach {
            assertThat(ToolResultShaper.shape("list_ledger_journals", it, 20))
                .startsWith(it.take(20) + "\n")
                .contains("result truncated to fit the model context")
        }
    }

    @Test
    fun `an AML list keeps the flag that marks a placeholder party`() {
        val body = """[{"id":"c-1","idempotencyKey":"k","partyId":"0","partyResolved":false,"status":"OPEN"}]"""

        val row = json(ToolResultShaper.shape("aml_list_cases", body, MAX))[0]

        assertThat(row["partyResolved"].asBoolean()).isFalse()
        assertThat(row.has("idempotencyKey")).isFalse()
    }

    private companion object {
        const val MAX = 3000
    }
}

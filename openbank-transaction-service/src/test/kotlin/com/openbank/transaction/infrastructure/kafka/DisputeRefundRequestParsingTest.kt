// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.kafka

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID

class DisputeRefundRequestParsingTest {
    private val mapper = ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    @Test
    fun `an approved refund of an unauthorised payment is read`() {
        val request = checkNotNull(parse(event()))
        assertThat(request.fullRefund).isTrue()
        assertThat(request.amount).isEqualTo(BigDecimal("700.10"))
        assertThat(request.currencyCode).isEqualTo("CZK")
        assertThat(request.dueDate).hasToString("2026-12-03")
        assertThat(listOf(request.makerId, request.checkerId)).containsExactly("maker", "checker")
        assertThat(request.attempt).isEqualTo(2)
    }

    @Test
    fun `every other event on the topic is skipped, also one that does not name its category`() {
        assertThat(parse(event("eventType" to "\"dispute.resolved\""))).isNull()
        assertThat(parse(event("eventType" to "\"complaint.received\""))).isNull()
        assertThat(parse(event("disputeType" to "\"DUPLICATE\""))).isNull()
        assertThat(parse(event("disputeType" to null))).isNull()
    }

    @Test
    fun `a missing decision is passed on for the policy to refuse`() {
        val request = checkNotNull(parse(event("decidedBy" to "null", "approvedBy" to null)))
        assertThat(request.makerId).isNull()
        assertThat(request.checkerId).isNull()
    }

    @Test
    fun `a request that cannot be read is an error, never a skipped event`() {
        listOf(
            event("amount" to null),
            event("amount" to "\"700.10\""),
            event("amount" to "0.0000001"),
            event("currency" to null),
            event("refundDueDate" to null),
            event("outcome" to "\"REJECTED\""),
            event("refundAttempt" to null),
            event("refundAttempt" to "0"),
            event("refundAttempt" to "1.5"),
            event("transactionId" to "\"not-a-uuid\""),
        ).forEach { json ->
            assertThatThrownBy { parse(json) }.`as`(json).isInstanceOf(Exception::class.java)
        }
    }

    @Test
    fun `a manual payment names its dispute`() {
        val id = UUID.randomUUID()
        val json = """{"eventType":"dispute.refund_paid_manually","disputeId":"$id"}"""
        assertThat(parseManualRefund(mapper.readTree(json))).isEqualTo(id)
        assertThat(parseManualRefund(mapper.readTree(event()))).isNull()
    }

    private fun parse(json: String) = parseDisputeRefundRequest(mapper.readTree(json))

    /** The payload dispute-service writes; a null override removes the field. */
    private fun event(vararg overrides: Pair<String, String?>): String {
        val fields = linkedMapOf<String, String?>(
            "eventType" to "\"dispute.remediation_requested\"",
            "disputeId" to "\"${UUID.randomUUID()}\"",
            "accountId" to "\"${UUID.randomUUID()}\"",
            "transactionId" to "\"${UUID.randomUUID()}\"",
            "disputeType" to "\"UNAUTHORIZED\"",
            "outcome" to "\"UPHELD\"",
            "amount" to "700.10",
            "currency" to "\"CZK\"",
            "refundDueDate" to "\"2026-12-03\"",
            "decidedBy" to "\"maker\"",
            "approvedBy" to "\"checker\"",
            "refundAttempt" to "2",
        )
        fields.putAll(overrides)
        return fields.filterValues { it != null }.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
    }
}

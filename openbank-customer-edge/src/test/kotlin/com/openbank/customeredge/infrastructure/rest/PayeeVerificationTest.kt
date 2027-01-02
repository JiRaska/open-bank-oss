// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.openbank.customeredge.domain.model.CustomerIdentity
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.util.Optional
import java.util.UUID

/** The parts of the payee verification the HTTP journey ([PayeeVerificationIT]) cannot isolate. */
class PayeeVerificationTest {

    private val person = CustomerIdentity(UUID.randomUUID())
    private val payment = PayeeCheckRequest(
        "payments.sepa",
        UUID.randomUUID().toString(),
        "DE89370400440532013000",
        "Erika Mustermann",
        "120.00",
        "EUR",
    )
    private val meters = SimpleMeterRegistry()
    private val audit = mockk<EdgeAuditPublisher>(relaxed = true)

    private fun gate(
        upstream: UpstreamClient,
        enforce: Boolean = true,
        timeoutMs: Long = 4000,
        url: String = "http://vop",
    ) = PayeeVerification(upstream, audit, meters, url, enforce, timeoutMs)

    private fun answering(body: String) = mockk<UpstreamClient> {
        every { postWithin(any(), any(), any(), any()) } returns Response.ok(body).build()
    }

    private fun hash(
        p: PayeeCheckRequest = payment,
        r: PayeeResult = PayeeResult(PayeeOutcome.MATCH),
        who: CustomerIdentity = person,
        proposal: String? = null,
    ) = PayeeVerification.documentHash(who, p, r, proposal)

    @Test
    fun `switched off it asks nobody and decides nothing`() {
        val upstream = mockk<UpstreamClient>()
        assertThat(gate(upstream, enforce = false).decide(person, payment, null)).isNull()
        verify(exactly = 0) { upstream.postWithin(any(), any(), any(), any()) }
    }

    @Test
    fun `the signed hash changes with every field of the instruction and of the result`() {
        val variants = listOf(
            hash(),
            hash(payment.copy(operation = "payments.sepaInstant")),
            hash(payment.copy(debtorAccountId = UUID.randomUUID().toString())),
            hash(payment.copy(creditorIban = "FR7630006000011234567890189")),
            hash(payment.copy(creditorName = "Erika Musterman")),
            hash(payment.copy(amount = "120.01")),
            hash(payment.copy(currency = "CZK")),
            hash(who = CustomerIdentity(UUID.randomUUID())),
            hash(proposal = "a".repeat(64)),
            hash(r = PayeeResult(PayeeOutcome.CLOSE_MATCH, "E. Mustermann")),
            hash(r = PayeeResult(PayeeOutcome.CLOSE_MATCH, "F. Mustermann")),
            hash(r = PayeeResult(PayeeOutcome.NO_MATCH)),
            hash(r = PayeeResult(PayeeOutcome.NOT_VERIFIABLE)),
            hash(r = PayeeResult(PayeeOutcome.UNAVAILABLE)),
        )
        assertThat(variants).doesNotHaveDuplicates()
        // Formatting alone does not force the customer to sign again.
        assertThat(hash(payment.copy(amount = "120", creditorIban = "de89 3704 0044 0532 0130 00"))).isEqualTo(hash())
    }

    @Test
    fun `a separator inside a name cannot make two instructions look the same`() {
        val a = payment.copy(creditorName = "A3:120", amount = "1")
        val b = payment.copy(creditorName = "A", amount = "31201")
        assertThat(hash(a)).isNotEqualTo(hash(b))
    }

    @Test
    fun `an assistant proposal keeps its own id and its hash is part of what is signed`() {
        val proposal = mapOf("approvalRequestId" to "mcp-proposal:1", "payloadSha256" to "b".repeat(64))
        val bound = gate(answering("""{"status":"match"}""")).decide(person, payment, null, proposal)
            as PayeeDecision.Bound
        assertThat(bound.linking["approvalRequestId"]).isEqualTo("mcp-proposal:1")
        assertThat(bound.linking["payloadSha256"]).isEqualTo(hash(proposal = "b".repeat(64))).isNotEqualTo(hash())
    }

    @Test
    fun `the outcome is counted and audited without the payee's name or account`() {
        val details = mutableListOf<Map<String, String?>>()
        every { audit.emit(any(), any(), any(), any(), any(), capture(details)) } returns Unit
        gate(answering("""{"status":"close_match","matchedName":"Erika M."}""")).decide(person, payment, "close_match")

        assertThat(meters.get(PayeeVerification.METRIC).tag("outcome", "close_match").counter().count()).isEqualTo(1.0)
        verify(exactly = 0) { audit.emit(any(), any(), any(), "SUCCESS", any(), any()) }
        assertThat(details.single()).containsEntry("payeeVerification", "close_match")
            .containsEntry("confirmation", "close_match")
        assertThat(details.single().toString()).doesNotContain("Erika", payment.creditorIban)
    }

    @Test
    fun `a slow verification is cut off at its own budget and reported as unavailable`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/protocol/openid-connect/token") { ex ->
                val token = """{"access_token":"t","expires_in":300}""".toByteArray()
                ex.sendResponseHeaders(200, token.size.toLong())
                ex.responseBody.use { it.write(token) }
            }
            createContext("/api/v1/vop/verify") { Thread.sleep(SLOW_MS) }
            start()
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val upstream = UpstreamClient().apply {
                tlsConfigurationName = Optional.empty()
                tlsTrustCertificateFile = Optional.empty()
                tokenEndpointBase = base
            }
            val started = System.nanoTime()
            val decision = gate(upstream, timeoutMs = 300, url = base).decide(person, payment, "unavailable")
            assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(SLOW_MS)
            assertThat((decision as PayeeDecision.Bound).result.outcome).isEqualTo(PayeeOutcome.UNAVAILABLE)
        } finally {
            server.stop(0)
        }
    }

    private companion object {
        const val SLOW_MS = 3_000L
    }
}

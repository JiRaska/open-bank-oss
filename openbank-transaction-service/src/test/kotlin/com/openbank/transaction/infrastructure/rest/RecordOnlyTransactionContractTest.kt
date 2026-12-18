// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.api.error.DomainExceptionMapper
import com.openbank.libs.authz.Authorize
import com.openbank.transaction.application.port.`in`.RecordOnlyResult
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionCommand
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionUseCase
import com.openbank.transaction.application.usecase.RecordOnlyRejectedException
import com.openbank.transaction.domain.model.RecordOnlyErrorCode
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.infrastructure.observability.MicrometerRecordOnlyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.core.SecurityContext
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

/**
 * ADR-0392 contract: the endpoint's access gates, the published OpenAPI shape, the status each
 * refusal maps to, and the boot-time metric series.
 */
class RecordOnlyTransactionContractTest {

    private val method = RecordOnlyTransactionResource::class.java.declaredMethods.single { it.name == "record" }

    @Test
    fun `only ROLE_API reaches it and its OPA action is transaction-record`() {
        assertThat(method.getAnnotation(RolesAllowed::class.java).value).containsExactly("ROLE_API")
        assertThat(method.getAnnotation(Authorize::class.java).action).isEqualTo("transaction.record")
    }

    @Test
    fun `producers are exactly interest billing and factoring, keyed by verified client id`() {
        assertThat(RecordOnlyProducer.ofClientId("openbank-interest")).isEqualTo(RecordOnlyProducer.INTEREST)
        assertThat(RecordOnlyProducer.ofClientId("openbank-billing")).isEqualTo(RecordOnlyProducer.BILLING)
        assertThat(RecordOnlyProducer.ofClientId("openbank-factoring")).isEqualTo(RecordOnlyProducer.FACTORING)
        assertThat(RecordOnlyProducer.entries).containsExactly(
            RecordOnlyProducer.INTEREST,
            RecordOnlyProducer.BILLING,
            RecordOnlyProducer.FACTORING,
        )
        // Settlement deferred to #17837: its client id resolves to no producer, so it is refused (403).
        listOf("openbank-settlement", "openbank-edge", "openbank-services", "openbank-transaction", null, "").forEach {
            assertThat(RecordOnlyProducer.ofClientId(it)).describedAs("client %s", it).isNull()
        }
    }

    @Test
    fun `a spoofed producer field in the body is ignored, the identity decides`(): Unit = runBlocking {
        val body = """{"transactionId":"$TX","journalId":"$TX","accountId":"$TX","side":"CREDIT",
            "amount":1.00,"currencyCode":"CZK","type":"FEE","description":"Fee","producer":"interest"}"""
        val request = jacksonObjectMapper().readValue(body, RecordOnlyTransactionRequest::class.java)
        val useCase = mockk<RecordOnlyTransactionUseCase>()
        val seen = slot<RecordOnlyTransactionCommand>()
        coEvery { useCase.record(capture(seen)) } answers {
            RecordOnlyResult(mockk(relaxed = true), true)
        }
        val billing = mockk<JsonWebToken>()
        every { billing.subject } returns "sa"
        every { billing.getClaim<Any?>("azp") } returns "openbank-billing"
        every { billing.getClaim<Any?>("preferred_username") } returns "service-account-openbank-billing"
        val ctx = mockk<SecurityContext>()
        every { ctx.userPrincipal } returns billing

        runCatching { RecordOnlyTransactionResource(useCase).record(request, ctx) }

        assertThat(seen.captured.producer).isEqualTo(RecordOnlyProducer.BILLING)
    }

    @Test
    fun `a client that is not a named producer is 403 before the use case runs`(): Unit = runBlocking {
        // openbank-settlement included: deferred to #17837 (one journal, two customer pockets under
        // one transactionId), so it must be refused exactly like any other non-producer.
        listOf("openbank-edge", "openbank-settlement").forEach { clientId ->
            val useCase = mockk<RecordOnlyTransactionUseCase>()
            val caller = mockk<JsonWebToken>()
            every { caller.subject } returns "sa"
            every { caller.getClaim<Any?>("azp") } returns clientId
            every { caller.getClaim<Any?>("preferred_username") } returns "service-account-$clientId"
            val ctx = mockk<SecurityContext>()
            every { ctx.userPrincipal } returns caller
            assertThatThrownBy {
                runBlocking { RecordOnlyTransactionResource(useCase).record(RecordOnlyTransactionRequest(), ctx) }
            }
                .describedAs("client %s", clientId)
                .isInstanceOf(ForbiddenException::class.java)
            coVerify(exactly = 0) { useCase.record(any()) }
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `openapi publishes the operation and every request field the resource reads`() {
        val spec = Yaml().load<Map<String, Any>>(javaClass.getResourceAsStream("/openapi.yaml"))
        val paths = spec["paths"] as Map<String, Map<String, Map<String, Any>>>
        val op = paths.getValue("/api/v1/transactions/record-only").getValue("post")
        assertThat(op["operationId"]).isEqualTo("recordOnlyTransaction")
        assertThat((op["responses"] as Map<String, Any>).keys).contains("201", "200", "409", "422", "503")
        val schema = ((spec["components"] as Map<String, Any>)["schemas"] as Map<String, Map<String, Any>>)
            .getValue("RecordOnlyTransactionRequest")
        val published = (schema["properties"] as Map<String, Any>).keys
        val read = RecordOnlyTransactionRequest::class.java.declaredFields
            .filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet()
        assertThat(published).isEqualTo(read)
        assertThat(schema["required"] as List<String>).containsExactlyInAnyOrderElementsOf(read)
    }

    @Test
    fun `retryable refusals are 503 with Retry-After, mismatch 422, conflicts 409`() {
        val mapper = DomainExceptionMapper()
        RecordOnlyFailureReason.entries.filter { it.isRefusal }.forEach { reason ->
            val r = mapper.toResponse(RecordOnlyRejectedException(reason, "x"))
            val expected = when {
                reason.retryable -> 503
                reason.category == com.openbank.libs.domain.error.ErrorCategory.RULE_VIOLATION ->
                    422
                else -> 409
            }
            assertThat(r.status).describedAs("%s", reason).isEqualTo(expected)
            assertThat(
                r.getHeaderString("Retry-After") != null,
            ).describedAs("%s Retry-After", reason).isEqualTo(reason.retryable)
        }
        assertThat(RecordOnlyFailureReason.entries.filter { it.isRefusal }.map { it.isWellFormedCode() })
            .containsOnly(true)
        // journal_origin_missing is a metric label only: an accepted record, never a wire error code.
        assertThat(RecordOnlyFailureReason.entries.filterNot { it.isRefusal })
            .containsExactly(RecordOnlyFailureReason.JOURNAL_ORIGIN_MISSING)
        assertThat(RecordOnlyErrorCode.entries.map { it.name }).noneMatch { it.contains("ORIGIN_MISSING") }
        assertThat(RecordOnlyFailureReason.entries.filter { it.isRefusal && it.retryable }.map { it.label })
            .containsExactlyInAnyOrder(
                "journal_not_found",
                "journal_not_posted",
                "ledger_unavailable",
                "producer_not_configured",
            )
    }

    @Test
    fun `every producer x reason series exists at zero before the first failure`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerRecordOnlyMetrics(registry)
        val counters = registry.find(MicrometerRecordOnlyMetrics.METRIC).counters()
        assertThat(counters).hasSize(RecordOnlyProducer.entries.size * RecordOnlyFailureReason.entries.size)
        assertThat(counters.map { it.count() }).containsOnly(0.0)

        metrics.failure(RecordOnlyProducer.BILLING, RecordOnlyFailureReason.LEDGER_MISMATCH)
        val hit = registry.get(MicrometerRecordOnlyMetrics.METRIC)
            .tag("producer", "billing").tag("reason", "ledger_mismatch").counter()
        assertThat(hit.count()).isEqualTo(1.0)
    }
}

private const val TX = "6f1d2c3b-0000-4000-8000-000000000001"

private fun RecordOnlyFailureReason.isWellFormedCode() =
    com.openbank.libs.domain.error.ErrorCode.isWellFormed(refusalCode().code)

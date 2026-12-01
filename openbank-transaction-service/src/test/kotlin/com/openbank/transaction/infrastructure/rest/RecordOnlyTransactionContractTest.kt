// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.transaction.application.usecase.RecordOnlyRejectedException
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.infrastructure.observability.MicrometerRecordOnlyMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.annotation.security.RolesAllowed
import org.assertj.core.api.Assertions.assertThat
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
    fun `producers are exactly interest and billing, keyed by verified client id`() {
        assertThat(RecordOnlyProducer.ofClientId("openbank-interest")).isEqualTo(RecordOnlyProducer.INTEREST)
        assertThat(RecordOnlyProducer.ofClientId("openbank-billing")).isEqualTo(RecordOnlyProducer.BILLING)
        listOf("openbank-edge", "openbank-services", "openbank-transaction", null, "").forEach {
            assertThat(RecordOnlyProducer.ofClientId(it)).describedAs("client %s", it).isNull()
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
        val mapper = RecordOnlyRejectedExceptionMapper()
        RecordOnlyFailureReason.entries.forEach { reason ->
            val r = mapper.toResponse(RecordOnlyRejectedException(reason, "x"))
            val expected = when {
                reason.retryable -> 503
                reason == RecordOnlyFailureReason.JOURNAL_MISMATCH -> 422
                else -> 409
            }
            assertThat(r.status).describedAs("%s", reason).isEqualTo(expected)
            assertThat(r.getHeaderString("Retry-After") != null).describedAs("%s Retry-After", reason).isEqualTo(reason.retryable)
        }
        assertThat(RecordOnlyFailureReason.entries.filter { it.retryable }.map { it.label })
            .containsExactlyInAnyOrder("journal_not_found", "journal_not_posted", "ledger_unavailable")
    }

    @Test
    fun `every producer x reason series exists at zero before the first failure`() {
        val registry = SimpleMeterRegistry()
        val metrics = MicrometerRecordOnlyMetrics(registry)
        val counters = registry.find(MicrometerRecordOnlyMetrics.METRIC).counters()
        assertThat(counters).hasSize(RecordOnlyProducer.entries.size * RecordOnlyFailureReason.entries.size)
        assertThat(counters.map { it.count() }).containsOnly(0.0)

        metrics.failure(RecordOnlyProducer.BILLING, RecordOnlyFailureReason.JOURNAL_MISMATCH)
        val hit = registry.get(MicrometerRecordOnlyMetrics.METRIC)
            .tag("producer", "billing").tag("reason", "journal_mismatch").counter()
        assertThat(hit.count()).isEqualTo(1.0)
    }
}

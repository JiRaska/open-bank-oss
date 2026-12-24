// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.time.Clock
import java.util.UUID

/**
 * The edge forwards dispute answers unchanged, so the customer sees whatever dispute-service puts in
 * them. This pins both halves: which two endpoints the edge calls, and that dispute-service publishes
 * those two as its customer view, without the names of staff and without internal reasons.
 */
class CustomerDisputeViewTest {
    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val mapper = ObjectMapper()

    /** Every other upstream call fails the test, because the mock is strict. */
    private val upstream = mockk<UpstreamClient> {
        every { get("$ACCOUNTS/api/v1/accounts/$account", any()) } returns
            Response.ok("""{"id":"$account","partyId":"$party"}""").build()
        every { get("$DISPUTES/api/v1/disputes/account/$account", any()) } returns Response.ok("listed").build()
        every { post("$DISPUTES/api/v1/disputes", any(), any()) } returns
            Response.status(CREATED).entity("opened").build()
    }

    private val edge = CustomerEdgeResource(
        upstream,
        mockk(relaxed = true),
        inMemoryPaymentSessionStore(),
        mockk(relaxed = true),
        mockk(relaxed = true),
        Clock.systemUTC(),
    ).apply {
        partyMergeResolver = mockk { every { resolve(any()) } answers { firstArg() } }
        jwt = mockk {
            every { getClaim<String>("party_id") } returns party.toString()
            every { subject } returns party.toString()
        }
        objectMapper = mapper
        accountServiceUrl = ACCOUNTS
        disputeServiceUrl = DISPUTES
    }

    @Test
    fun `the edge reads and opens disputes only through the customer view`() {
        assertThat(edge.listDisputes(account).entity).isEqualTo("listed")
        assertThat(edge.createDispute("""{"accountId":"$account"}""").entity).isEqualTo("opened")
    }

    @Test
    fun `that view names no staff and gives no internal reason`() {
        val published = File("../openbank-dispute-service/src/main/resources/openapi.yaml")
        val contract = mapper.valueToTree<JsonNode>(published.inputStream().use { Yaml().load<Any>(it) })
        fun answer(path: String, method: String, code: String) = contract.path("paths").path(path).path(method)
            .path("responses").path(code).path("content").path("application/json").path("schema")
        val view = "#/components/schemas/CustomerDispute"
        assertThat(answer("/api/v1/disputes", "post", "201").path("\$ref").asText()).isEqualTo(view)
        assertThat(
            answer("/api/v1/disputes/account/{accountId}", "get", "200").path("items").path("\$ref").asText(),
        ).isEqualTo(view)

        val schemas = contract.path("components").path("schemas")
        val fields = listOf("CustomerDispute", "CustomerRefund").flatMap { schema ->
            schemas.path(schema).path("properties").fieldNames().asSequence().toList()
        }
        assertThat(fields).contains("id", "status", "refund", "dueDate")
        assertThat(fields).noneMatch { it.endsWith("By") || it.contains("reason", ignoreCase = true) }
    }

    private companion object {
        const val ACCOUNTS = "http://account"
        const val DISPUTES = "http://dispute"
        const val CREATED = 201
    }
}

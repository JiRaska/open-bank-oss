// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectAccountScope
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectRequests
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectReview
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectSelection
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnectionActivityPage
import com.openbank.customeredge.infrastructure.rest.CustomerMcpConnections
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import com.openbank.libs.testing.openapi.OpenApiWireValidator
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.UUID

class McpConnectProxyTest {
    private val caller = UUID.randomUUID()
    private val mergedParty = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val requestRef = "e".repeat(64)
    private val delegationOrigin = "http://delegation-service.delegation.svc:8126"
    private val requestsUrl = "$delegationOrigin/api/v1/delegations/mcp-connect/customer/requests"
    private val reviewPath = "/api/v1/delegations/mcp-connect/customer/requests/$requestRef"
    private val connectionId = UUID.randomUUID()
    private val connectionsUrl = "$delegationOrigin/api/v1/delegations/mcp-connect/customer/connections"
    private val mapper = jacksonObjectMapper()

    private fun edge(
        upstream: UpstreamClient,
        azp: String = "openbank-app",
        act: Boolean = false,
        tokenAudience: Set<String> = setOf("openbank-edge"),
        enabled: Boolean = true,
        nativeEnabled: Boolean = false,
        actingFor: String? = null,
    ) = CustomerEdgeResource(
        upstream,
        mockk(relaxed = true),
        inMemoryPaymentSessionStore(),
        mockk(relaxed = true),
        mockk(relaxed = true),
        Clock.systemUTC(),
    ).apply {
        jwt = mockk {
            every { getClaim<String>("party_id") } returns caller.toString()
            every { subject } returns caller.toString()
            every { getClaim<Any?>("azp") } returns azp
            every { containsClaim("act") } returns act
            every { audience } returns tokenAudience
        }
        objectMapper = mapper
        partyMergeResolver = mockk { every { resolve(caller) } returns mergedParty }
        delegationServiceUrl = delegationOrigin
        configureMcpConnect(enabled)
        mcpNativeConnectEnabled = nativeEnabled
        if (actingFor != null) {
            requestHeaders = mockk { every { getHeaderString("X-Acting-For") } returns actingFor }
        }
    }

    private fun reviewJson(party: UUID = mergedParty) = """
        {
          "requestRef":"$requestRef","partyId":"$party","clientId":"synthetic-assistant","redirectHost":"localhost",
          "resource":"https://mcp.test/customer/mcp","scopes":["openid"],"parJkt":"test-public-thumbprint",
          "expiresAtEpochSecond":1800000000,"status":"SELECTED","accounts":[],"ownerOnly":"never forwarded"
        }
    """.trimIndent()

    @Test
    fun `list and detail scope owner calls to the canonical app party and redact unexpected upstream fields`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(requestsUrl, mergedParty.toString()) } returns
            Response.ok("""{"requests":[${reviewJson()}],"unexpected":"private"}""").build()
        every {
            upstream.getToService(delegationOrigin, reviewPath, emptyMap(), mergedParty.toString())
        } returns Response.ok(reviewJson()).build()

        val edge = edge(upstream)
        val list = edge.listMcpConnectRequests()
        val detail = edge.getMcpConnectRequest(requestRef)
        assertThat(list.status).isEqualTo(200)
        assertThat(list.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")
        val request = (list.entity as CustomerMcpConnectRequests).requests.single()
        assertThat(request.requestRef).isEqualTo(requestRef)
        assertThat(request.partyId).isEqualTo(mergedParty)
        assertThat(detail.entity).isEqualTo(request)
        val json = mapper.writeValueAsString(list.entity)
        assertThat(json).doesNotContain("ownerOnly", "unexpected", "challengeId")
        val contract = OpenApiWireValidator()
        assertThat(contract.violations(json, "/mcp/connect-requests")).isEmpty()
        assertThat(contract.violations(mapper.writeValueAsString(detail.entity), "/mcp/connect-requests/{requestRef}"))
            .isEmpty()
    }

    @Test
    fun `hosted review uses the configured delegation authority and separate path`() {
        val upstream = mockk<UpstreamClient>()
        val path = "/api/v1/delegations/mcp-connect/customer/requests-v2/$requestRef"
        val hosted = mapper.readTree(reviewJson()).deepCopy<com.fasterxml.jackson.databind.node.ObjectNode>()
        hosted.remove("parJkt")
        hosted.put("parBinding", "confidential_client")
        every { upstream.getToService(delegationOrigin, path, emptyMap(), mergedParty.toString()) } returns
            Response.ok(mapper.writeValueAsString(hosted)).build()

        val edge = edge(upstream)
        assertThat(edge.getMcpConnectRequestV2("invalid/ref").status).isEqualTo(400)
        val review = edge.getMcpConnectRequestV2(requestRef)
        assertThat(review.status).isEqualTo(200)
        val json = mapper.writeValueAsString(review.entity)
        assertThat(json).contains("confidential_client").doesNotContain("parJkt", "ownerOnly")
        assertThat(OpenApiWireValidator().violations(json, "/mcp/connect-requests-v2/{requestRef}")).isEmpty()
        verify(exactly = 1) { upstream.getToService(any(), any(), any(), any()) }
    }

    @Test
    fun `native app session may review and select V2 only for its authenticated party`() {
        val upstream = mockk<UpstreamClient>()
        val path = "/api/v1/delegations/mcp-connect/customer/requests-v2/$requestRef"
        val selection = CustomerMcpConnectSelection(
            listOf(CustomerMcpConnectAccountScope(account, listOf("ACCOUNT_READ_BALANCES"))),
        )
        every { upstream.getToService(delegationOrigin, path, emptyMap(), caller.toString()) } returns
            Response.ok(reviewJson(caller)).build()
        every {
            upstream.putToService(
                delegationOrigin,
                "$path/selection",
                caller.toString(),
                mapper.writeValueAsString(selection),
            )
        } returns Response.ok(reviewJson(caller)).build()
        val nativeClient = "openbank-edge-webauthn"
        val allowed = edge(upstream, azp = nativeClient, nativeEnabled = true)
        assertThat(allowed.getMcpConnectRequestV2(requestRef).status).isEqualTo(200)
        assertThat(allowed.selectMcpConnectAccountsV2(requestRef, selection).status).isEqualTo(200)
        assertThat(allowed.getMcpConnectRequest(requestRef).status).isEqualTo(403)
        assertThat(allowed.listMcpConnectRequestsV2().status).isEqualTo(403)

        val refused = listOf(
            edge(upstream, azp = nativeClient),
            edge(upstream, azp = nativeClient, nativeEnabled = true, act = true),
            edge(upstream, azp = nativeClient, nativeEnabled = true, actingFor = account.toString()),
            edge(upstream, azp = nativeClient, nativeEnabled = true, tokenAudience = setOf("openbank-app")),
        )
        refused.forEach { candidate ->
            assertThat(candidate.getMcpConnectRequestV2(requestRef).status).isEqualTo(403)
            assertThat(candidate.selectMcpConnectAccountsV2(requestRef, selection).status).isEqualTo(403)
        }
        verify(exactly = 1) { upstream.getToService(any(), any(), any(), any()) }
        verify(exactly = 1) { upstream.putToService(any(), any(), any(), any()) }
    }

    @Test
    fun `selection forwards typed accounts on PUT using only the authenticated party`() {
        val upstream = mockk<UpstreamClient>()
        val selection = CustomerMcpConnectSelection(
            listOf(CustomerMcpConnectAccountScope(account, listOf("ACCOUNT_READ_BALANCES"))),
        )
        every {
            upstream.putToService(
                delegationOrigin,
                "$reviewPath/selection",
                mergedParty.toString(),
                mapper.writeValueAsString(selection),
            )
        } returns Response.ok(reviewJson()).build()
        val edge = edge(upstream)
        val reply = edge.selectMcpConnectAccounts(requestRef, selection)
        assertThat(reply.status).isEqualTo(200)
        assertThat(reply.entity).isInstanceOf(CustomerMcpConnectReview::class.java)
        verify(exactly = 1) { upstream.putToService(any(), any(), any(), any()) }
        every {
            upstream.putToService(delegationOrigin, "$reviewPath/selection", mergedParty.toString(), any())
        } returns
            Response.status(403).entity("""{"internalReason":"never forwarded"}""").build()
        val denied = edge.selectMcpConnectAccounts(requestRef, selection)
        assertThat(denied.status).isEqualTo(403)
        assertThat(denied.entity.toString()).doesNotContain("internalReason")

        every {
            upstream.putToService(
                delegationOrigin,
                "/api/v1/delegations/mcp-connect/customer/requests-v2/$requestRef/selection",
                mergedParty.toString(),
                mapper.writeValueAsString(selection),
            )
        } returns Response.ok(reviewJson()).build()
        assertThat(edge.selectMcpConnectAccountsV2(requestRef, selection).status).isEqualTo(200)
    }

    @Test
    fun `null account and capability elements return 400 without forwarding`() {
        val upstream = mockk<UpstreamClient>()
        val edge = edge(upstream)
        val inputs = mapOf(
            """{"accounts":[null]}""" to "accounts[0]",
            """{"accounts":[{"accountId":"$account","capabilities":[null]}]}""" to "accounts[0].capabilities[0]",
        )

        inputs.forEach { (payload, expectedIndex) ->
            val selection = mapper.readValue(payload, CustomerMcpConnectSelection::class.java)
            val reply = edge.selectMcpConnectAccounts(requestRef, selection)
            assertThat(reply.status).isEqualTo(400)
            assertThat(reply.entity.toString()).contains(expectedIndex)
            assertThat(reply.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")
        }
        verify(exactly = 0) { upstream.putToService(any(), any(), any(), any()) }
    }

    @Test
    fun `disabled wrong identity and malformed references do not reach the owner`() {
        val upstream = mockk<UpstreamClient>()
        assertThat(edge(upstream, enabled = false).listMcpConnectRequests().status).isEqualTo(404)
        assertThat(edge(upstream, azp = "synthetic-assistant").listMcpConnectRequests().status).isEqualTo(403)
        assertThat(edge(upstream, act = true).listMcpConnectRequests().status).isEqualTo(403)
        assertThat(edge(upstream, tokenAudience = setOf("mcp-service")).listMcpConnectRequests().status).isEqualTo(403)
        val businessContext = edge(upstream).apply {
            requestHeaders = mockk {
                every { getHeaderString(CustomerEdgeResource.ACTING_FOR_HEADER) } returns account.toString()
            }
        }
        assertThat(businessContext.listMcpConnectRequests().status).isEqualTo(403)
        assertThat(edge(upstream).getMcpConnectRequest("invalid/ref").status).isEqualTo(400)
        assertThat(edge(upstream).selectMcpConnectAccounts(requestRef, null).status).isEqualTo(400)
        verify(exactly = 0) { upstream.get(any(), any()) }
        verify(exactly = 0) { upstream.getToService(any(), any(), any(), any()) }
        verify(exactly = 0) { upstream.putToService(any(), any(), any(), any()) }
    }

    @Test
    fun `connections list is scoped to the same party and matches the public contract`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(connectionsUrl, mergedParty.toString()) } returns
            Response.ok(connectionListJson(mergedParty)).build()
        val edge = edge(upstream)
        val listed = edge.listMcpConnections()
        assertThat(listed.status).isEqualTo(200)
        assertThat(listed.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")
        val body = listed.entity as CustomerMcpConnections
        assertThat(body.connections.single().connectionId).isEqualTo(connectionId)
        val json = mapper.writeValueAsString(body)
        assertThat(json).doesNotContain("ownerOnly")
        assertThat(OpenApiWireValidator().violations(json, "/mcp/connections")).isEmpty()
        every { upstream.get(connectionsUrl, mergedParty.toString()) } returns
            Response.ok(connectionListJson(caller)).build()
        assertThat(edge.listMcpConnections().status).isEqualTo(503)
    }

    @Test
    fun `native connection management is limited to the authenticated party`() {
        val upstream = mockk<UpstreamClient>()
        val nativeClient = "openbank-edge-webauthn"
        val revokeUrl = "$connectionsUrl/$connectionId/revoke"
        every { upstream.get(connectionsUrl, caller.toString()) } returnsMany listOf(
            Response.ok(connectionListJson(caller)).build(),
            Response.ok(connectionListJson(mergedParty)).build(),
        )
        every {
            upstream.post(revokeUrl, caller.toString(), "", idempotencyKey = connectionId.toString())
        } returnsMany listOf(Response.noContent().build(), Response.status(404).build())

        val native = edge(upstream, azp = nativeClient, nativeEnabled = true)
        assertThat(native.listMcpConnections().status).isEqualTo(200)
        assertThat(native.listMcpConnections().status).isEqualTo(503)
        assertThat(native.revokeMcpConnection(connectionId).status).isEqualTo(204)
        assertThat(native.revokeMcpConnection(connectionId).status).isEqualTo(404)

        val refused = listOf(
            edge(upstream, azp = nativeClient),
            edge(upstream, azp = "synthetic-assistant", nativeEnabled = true),
            edge(upstream, azp = nativeClient, nativeEnabled = true, act = true),
            edge(upstream, azp = nativeClient, nativeEnabled = true, actingFor = account.toString()),
            edge(upstream, azp = nativeClient, nativeEnabled = true, tokenAudience = setOf("openbank-app")),
        )
        refused.forEach { candidate ->
            assertThat(candidate.listMcpConnections().status).isEqualTo(403)
            assertThat(candidate.revokeMcpConnection(connectionId).status).isEqualTo(403)
        }
        verify(exactly = 2) { upstream.get(any(), any()) }
        verify(exactly = 2) { upstream.post(any(), any(), any(), idempotencyKey = any()) }
    }

    @Test
    fun `revoke passes verified party only and requires the owner's no content confirmation`() {
        val upstream = mockk<UpstreamClient>()
        val url = "$connectionsUrl/$connectionId/revoke"
        every { upstream.post(url, mergedParty.toString(), "", idempotencyKey = connectionId.toString()) } returnsMany
            listOf(
                Response.noContent().build(),
                Response.ok("""{"unexpected":true}""").build(),
                Response.status(404).build(),
            )
        val edge = edge(upstream)
        val revoked = edge.revokeMcpConnection(connectionId)
        assertThat(revoked.status).isEqualTo(204)
        assertThat(revoked.hasEntity()).isFalse()
        assertThat(revoked.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")
        assertThat(edge.revokeMcpConnection(connectionId).status).isEqualTo(503)
        assertThat(edge.revokeMcpConnection(connectionId).status).isEqualTo(404)
        assertThat(edge(upstream, act = true).revokeMcpConnection(connectionId).status).isEqualTo(403)
        assertThat(edge(upstream, enabled = false).revokeMcpConnection(connectionId).status)
            .isEqualTo(404)
        verify(exactly = 3) { upstream.post(url, mergedParty.toString(), "", idempotencyKey = connectionId.toString()) }
    }

    private fun connectionListJson(party: UUID) = """
        {
          "connections": [{
            "connectionId":"$connectionId","partyId":"$party","clientId":"synthetic-assistant",
            "resource":"https://mcp.test/customer/mcp","expiresAtEpochSecond":1800000000,
            "status":"ACTIVE","accounts":[],"ownerOnly":"never forwarded"
          }]
        }
    """.trimIndent()

    @Test
    fun `owner not found remains not found and invalid owner data fails as unavailable`() {
        val upstream = mockk<UpstreamClient>()
        every {
            upstream.getToService(delegationOrigin, reviewPath, emptyMap(), mergedParty.toString())
        } returns Response.status(404).build()
        every { upstream.get(requestsUrl, mergedParty.toString()) } returns Response.ok("{}").build()
        assertThat(edge(upstream).getMcpConnectRequest(requestRef).status).isEqualTo(404)
        assertThat(edge(upstream).listMcpConnectRequests().status).isEqualTo(503)
        every {
            upstream.getToService(delegationOrigin, reviewPath, emptyMap(), mergedParty.toString())
        } returns Response.ok(reviewJson(caller)).build()
        assertThat(edge(upstream).getMcpConnectRequest(requestRef).status).isEqualTo(503)
        every { upstream.get(requestsUrl, mergedParty.toString()) } returns
            Response.ok("""{"requests":[${reviewJson(caller)}]}""").build()
        assertThat(edge(upstream).listMcpConnectRequests().status).isEqualTo(503)
    }

    // --- #16650: connection metadata and activity ---

    private val activityUrl get() = "$connectionsUrl/$connectionId/activity"

    private fun activityJson(tool: String = "get_balance", cursor: String? = "djE6MTIzOjQ1") = """
        {
          "entries": [{
            "occurredAt":"2027-01-15T08:00:00Z","tool":"$tool","capability":"ACCOUNT_READ_BALANCES",
            "outcome":"ALLOWED","arguments":{"accountId":"never forwarded"}
          }],
          "nextCursor": ${cursor?.let { "\"$it\"" } ?: "null"},
          "ownerOnly": "never forwarded"
        }
    """.trimIndent()

    @Test
    fun `connection list carries client name and last use through the typed view`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(connectionsUrl, mergedParty.toString()) } returns Response.ok(
            connectionListJson(mergedParty).replace(
                "\"accounts\":[]",
                "\"accounts\":[],\"clientName\":\"Reference Assistant\",\"lastUsedAtEpochSecond\":1800000000",
            ),
        ).build()
        val body = edge(upstream).listMcpConnections().entity as CustomerMcpConnections
        val connection = body.connections.single()
        assertThat(connection.clientName).isEqualTo("Reference Assistant")
        assertThat(connection.lastUsedAtEpochSecond).isEqualTo(1_800_000_000L)
        val json = mapper.writeValueAsString(body)
        assertThat(OpenApiWireValidator().violations(json, "/mcp/connections")).isEmpty()
    }

    @Test
    fun `activity is read for the authenticated party only and re-serialised through the closed view`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get("$activityUrl?limit=20&cursor=djE6MTIzOjQ1", mergedParty.toString()) } returns
            Response.ok(activityJson()).build()
        val resp = edge(upstream).listMcpConnectionActivity(connectionId, "20", "djE6MTIzOjQ1")
        assertThat(resp.status).isEqualTo(200)
        assertThat(resp.getHeaderString(HttpHeaders.CACHE_CONTROL)).isEqualTo("no-store")
        val page = resp.entity as CustomerMcpConnectionActivityPage
        assertThat(page.entries.single().tool).isEqualTo("get_balance")
        val json = mapper.writeValueAsString(page)
        assertThat(json).doesNotContain("never forwarded").doesNotContain("ownerOnly").doesNotContain("arguments")
        assertThat(OpenApiWireValidator().violations(json, "/mcp/connections/{connectionId}/activity")).isEmpty()
        verify(exactly = 1) { upstream.get(any(), mergedParty.toString()) }
    }

    @Test
    fun `activity of a connection the owner does not attribute to this party is not found`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(activityUrl, mergedParty.toString()) } returns Response.status(404).build()
        assertThat(edge(upstream).listMcpConnectionActivity(connectionId, null, null).status).isEqualTo(404)
    }

    @Test
    fun `activity rejects an out of range limit or malformed cursor before any upstream call`() {
        val upstream = mockk<UpstreamClient>()
        listOf<Pair<String?, String?>>(
            "0" to null,
            "101" to null,
            "-1" to null,
            null to "",
            null to "a&partyId=x",
            null to "x".repeat(65),
        )
            .forEach { (limit, cursor) ->
                assertThat(edge(upstream).listMcpConnectionActivity(connectionId, limit, cursor).status)
                    .describedAs("limit=$limit cursor=$cursor").isEqualTo(400)
            }
        verify(exactly = 0) { upstream.get(any(), any()) }
        every { upstream.get(activityUrl, mergedParty.toString()) } returns Response.status(400).build()
        assertThat(edge(upstream).listMcpConnectionActivity(connectionId, null, null).status).isEqualTo(400)
    }

    @Test
    fun `activity fails as unavailable when the owner is down or answers something unrecognisable`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(activityUrl, mergedParty.toString()) } returnsMany listOf(
            Response.status(503).build(),
            Response.status(500).build(),
            Response.status(403).build(),
            Response.ok("{}").build(),
            Response.ok(activityJson(tool = "Get Balance; DROP")).build(),
            Response.ok(activityJson(cursor = "not a cursor")).build(),
            // An outcome outside delegation's closed vocabulary is unrecognisable, not passed on.
            Response.ok(activityJson().replace("\"ALLOWED\"", "\"MAYBE\"")).build(),
        )
        repeat(7) {
            assertThat(edge(upstream).listMcpConnectionActivity(connectionId, null, null).status)
                .describedAs("upstream answer #$it").isEqualTo(503)
        }
    }

    @Test
    fun `activity admits an eligible native session and refuses every other caller`() {
        val upstream = mockk<UpstreamClient>()
        val nativeClient = "openbank-edge-webauthn"
        every { upstream.get(activityUrl, caller.toString()) } returns Response.ok(activityJson()).build()
        assertThat(
            edge(upstream, azp = nativeClient, nativeEnabled = true).listMcpConnectionActivity(connectionId, null, null)
                .status,
        ).isEqualTo(200)
        val refused = listOf(
            edge(upstream, azp = nativeClient),
            edge(upstream, azp = "synthetic-assistant", nativeEnabled = true),
            edge(upstream, azp = "openbank-admin-ui", nativeEnabled = true),
            edge(upstream, azp = "openbank-edge", nativeEnabled = true),
            edge(upstream, azp = nativeClient, nativeEnabled = true, act = true),
            edge(upstream, act = true),
            edge(upstream, actingFor = account.toString()),
            edge(upstream, tokenAudience = setOf("mcp-service")),
        )
        refused.forEachIndexed { i, candidate ->
            assertThat(candidate.listMcpConnectionActivity(connectionId, null, null).status)
                .describedAs("refused caller #$i").isEqualTo(403)
        }
        assertThat(edge(upstream, enabled = false).listMcpConnectionActivity(connectionId, null, null).status)
            .isEqualTo(404)
        verify(exactly = 1) { upstream.get(any(), any()) }
    }

    @Test
    fun `a malformed cursor is a 400 and never reaches the owner`() {
        val upstream = mockk<UpstreamClient>()
        listOf("", "has space", "a&limit=100", "../x", "x".repeat(65), "djE6MTIz%3A45", "äö")
            .forEach { cursor ->
                assertThat(edge(upstream).listMcpConnectionActivity(connectionId, null, cursor).status)
                    .describedAs("cursor=$cursor").isEqualTo(400)
            }
        verify(exactly = 0) { upstream.get(any(), any()) }
    }

    @Test
    fun `a well-formed but forged cursor is the owner's 400, relayed as 400`() {
        val upstream = mockk<UpstreamClient>()
        every { upstream.get("$activityUrl?cursor=Zm9yZ2Vk", mergedParty.toString()) } returns
            Response.status(400).build()
        assertThat(edge(upstream).listMcpConnectionActivity(connectionId, null, "Zm9yZ2Vk").status).isEqualTo(400)
    }

    @Test
    fun `a cursor replayed on another connection is asked only of that connection, for this party`() {
        val upstream = mockk<UpstreamClient>()
        val other = UUID.randomUUID()
        val cursorFromA = "djE6MTIzOjQ1"
        val otherUrl = "$connectionsUrl/$other/activity?cursor=$cursorFromA"
        every { upstream.get(otherUrl, mergedParty.toString()) } returns
            Response.ok("""{"entries":[],"nextCursor":null}""").build()
        val page = edge(upstream).listMcpConnectionActivity(other, null, cursorFromA)
            .entity as CustomerMcpConnectionActivityPage
        assertThat(page.entries).isEmpty()
        verify(exactly = 1) { upstream.get(otherUrl, mergedParty.toString()) }
        verify(exactly = 0) { upstream.get(match { it.contains(connectionId.toString()) }, any()) }
    }

    @Test
    fun `a non-numeric limit is a 400, never the framework's 404, and never reaches the owner`() {
        val upstream = mockk<UpstreamClient>()
        listOf("abc", "", " 5", "5.0", "1e2", "0x10", "+5", "99999999999", "20;drop").forEach { limit ->
            assertThat(edge(upstream).listMcpConnectionActivity(connectionId, limit, null).status)
                .describedAs("limit=$limit").isEqualTo(400)
        }
        verify(exactly = 0) { upstream.get(any(), any()) }
    }
}

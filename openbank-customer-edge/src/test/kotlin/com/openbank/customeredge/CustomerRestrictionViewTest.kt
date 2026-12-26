// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.openbank.customeredge.infrastructure.rest.CustomerDelegationResource
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.CustomerRestrictionView
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.util.UUID

/** Every route that answers with an account, a card or a grant shows the customer view of it. */
class CustomerRestrictionViewTest {
    private val mapper = ObjectMapper()
    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val sharedAccount = UUID.randomUUID()
    private val card = UUID.randomUUID()
    private val sharedCard = UUID.randomUUID()
    private val grant = UUID.randomUUID()
    private val sca = UUID.randomUUID().toString()
    private val base = "http://127.0.0.1:1"

    @ParameterizedTest
    @CsvSource(
        "ACCOUNT_PENDING_ACTIVATION, ACCOUNT_PENDING_ACTIVATION",
        "ACCOUNT_DORMANT, ACCOUNT_DORMANT",
        "ACCOUNT_CLOSED, ACCOUNT_CLOSED",
        "ACCOUNT_FROZEN, ACCOUNT_FROZEN",
        "ACCOUNT_RESTRICTED, ACCOUNT_FROZEN",
        "LEGAL_ORDER, ACCOUNT_FROZEN",
        "account_closed, ACCOUNT_FROZEN",
        "A_REASON_ADDED_LATER, ACCOUNT_FROZEN",
    )
    fun `a standing reason is neutral unless it is listed`(reason: String, shown: String) {
        val answer = view("""{"data":[{"standing":{"mayDebit":false,"reason":"$reason","restrictionReason":"X"}}]}""")
        val expected = """{"data":[{"standing":{"mayDebit":false,"reason":"$shown"}}]}"""
        assertThat(answer).isEqualTo(mapper.readTree(expected))
    }

    @ParameterizedTest
    @CsvSource(
        nullValues = ["null"],
        value = [
            "blockedReason, LOST_OR_STOLEN, LOST_OR_STOLEN",
            "blockedReason, CUSTOMER_REQUEST, CUSTOMER_REQUEST",
            "blockedReason, Blocked by operator, null",
            "blockedReason, Cancelled by operator, null",
            "blockedReason, DELEGATION_REVOKED, null",
            "blockedReason, any operator text, null",
            "blockedReason, lost_or_stolen, null",
            "closedReason, SINGLE_USE_CONSUMED, SINGLE_USE_CONSUMED",
            "closedReason, VALIDITY_EXPIRED, VALIDITY_EXPIRED",
            "closedReason, Revoked by grantor, Revoked by grantor",
            "closedReason, any operator text, null",
            "closedReason, A_REASON_ADDED_LATER, null",
        ],
    )
    fun `a card or grant reason is left out unless it is listed`(field: String, reason: String, shown: String?) {
        val answer = view("""[{"status":"BLOCKED","$field":"$reason"}]""").path(0)
        assertThat(answer.has(field)).isTrue()
        assertThat(answer.path(field).textValue()).isEqualTo(shown)
        assertThat(answer.path("status").textValue()).isEqualTo("BLOCKED")
    }

    @Test
    fun `an unrestricted answer, the exact amount, the status and the headers stay`() {
        val body = """{"id":"a","standing":{"mayDebit":true,"mayCredit":true,"reason":null},"limit":120.00}"""
        val upstream = Response.status(CREATED).header("X-Test", "1").entity(body).build()
        val answer = CustomerRestrictionView.of(mapper, upstream)
        assertThat(answer.entity).isEqualTo(body)
        assertThat(answer.status).isEqualTo(CREATED)
        assertThat(answer.getHeaderString("X-Test")).isEqualTo("1")
    }

    @Test
    fun `a body that cannot be read is not passed on`() {
        val answer = CustomerRestrictionView.of(mapper, Response.status(502).entity("<html>internal</html>").build())
        assertThat(answer.entity).isEqualTo("{}")
        assertThat(answer.status).isEqualTo(502)
    }

    @ParameterizedTest
    @ValueSource(strings = ["list", "next-page", "read", "rename", "goal", "clear-goal"])
    fun `every account route answers with the customer view`(route: String) {
        val edge = edge()
        val shown = when (route) {
            "list" -> edge.listAccounts(null)
            "next-page" -> edge.listAccounts("c")
            "read" -> edge.getAccount(account)
            "rename" -> edge.renameAccount(account, """{"nickname":"n"}""")
            "goal" -> edge.updateSavingsGoal(account, """{"name":"n","targetMinorUnits":100}""")
            else -> edge.clearSavingsGoal(account)
        }.entity as String
        // Control: the upstream answer really was the source of this one.
        assertThat(shown).contains(account.toString(), "\"ACCOUNT_FROZEN\"")
        if (route == "list") assertThat(shown).contains(sharedAccount.toString())
        assertThat(shown).doesNotContain(INTERNAL, "restrictionReason")
    }

    @ParameterizedTest
    @ValueSource(strings = ["list", "freeze", "unfreeze", "block", "cancel", "limits", "controls"])
    fun `every card route answers with the customer view`(route: String) {
        val edge = edge()
        val shown = when (route) {
            "list" -> edge.listCards()

            "freeze" -> edge.freezeCard(card)

            "unfreeze" -> edge.unfreezeCard(card)

            "block" -> edge.blockCard(card)

            "cancel" -> edge.cancelCard(card, sca)

            "limits" -> edge.updateCardLimits(card, """{"dailyLimitMinorUnits":1,"monthlyLimitMinorUnits":2}""", null)

            else -> edge.updateCardControls(
                card,
                """{"contactlessEnabled":true,"onlineEnabled":true,"atmEnabled":true,"abroadEnabled":true}""",
            )
        }.entity as String
        assertThat(shown).contains(card.toString(), "\"BLOCKED\"", "\"blockedReason\":null")
        if (route == "list") assertThat(shown).contains(sharedCard.toString())
        assertThat(shown).doesNotContain(INTERNAL)
    }

    @ParameterizedTest
    @ValueSource(strings = ["by-me", "with-me", "read", "decline", "renounce", "revoke"])
    fun `every grant route answers with the customer view`(route: String) {
        val body = """{"id":"$grant","status":"SUSPENDED","closedReason":"$INTERNAL"}"""
        val upstream = mockk<UpstreamClient> {
            every { get(any(), any()) } returns Response.ok(body).build()
            every { post(any(), any(), any()) } returns Response.ok(body).build()
            every { delete(any(), any(), any()) } returns Response.ok(body).build()
        }
        val resource = CustomerDelegationResource(upstream).apply {
            jwt = mockk {
                every { getClaim<String>("party_id") } returns party.toString()
                every { subject } returns party.toString()
            }
            delegationServiceUrl = base
        }
        val shown = when (route) {
            "by-me" -> resource.sharedByMe()
            "with-me" -> resource.sharedWithMe()
            "read" -> resource.getById(grant)
            "decline" -> resource.decline(grant)
            "renounce" -> resource.renounce(grant)
            else -> resource.revoke(grant, null)
        }.entity
        assertThat(shown).isEqualTo("""{"id":"$grant","status":"SUSPENDED","closedReason":null}""")
    }

    private fun view(json: String): JsonNode =
        mapper.readTree(CustomerRestrictionView.of(mapper, Response.ok(json).build()).entity as String)

    private fun accountJson(id: UUID) = """{"id":"$id","partyId":"$party","status":"FROZEN","standing":""" +
        """{"mayDebit":false,"mayCredit":false,"reason":"$INTERNAL","restrictionReason":"ACCOUNT_RESTRICTED"}}"""

    private fun cardJson(id: UUID) = """{"id":"$id","partyId":"$party","status":"BLOCKED",""" +
        """"dailyLimitMinorUnits":5,"monthlyLimitMinorUnits":9,"blockedReason":"$INTERNAL"}"""

    private fun grantJson(type: String, id: UUID, capability: String) =
        """{"status":"ACTIVE","resourceType":"$type","resourceId":"$id","capabilities":["$capability"]}"""

    private fun edge(): CustomerEdgeResource {
        val grants = listOf(
            grantJson("ACCOUNT", sharedAccount, "ACCOUNT_READ_BALANCES"),
            grantJson("CARD", sharedCard, "CARD_VIEW"),
        )
        fun answer(url: String): Response = when {
            "/delegations/grantee/" in url -> Response.ok(grants.toString()).build()
            "/cards/party/" in url -> Response.ok("[${cardJson(card)}]").build()
            "/cards/$sharedCard" in url -> Response.ok(cardJson(sharedCard)).build()
            "/cards/" in url -> Response.ok(cardJson(card)).build()
            "/accounts/$sharedAccount" in url -> Response.ok(accountJson(sharedAccount)).build()
            "/accounts/" in url -> Response.ok(accountJson(account)).build()
            "/sca/" in url -> Response.ok("""{"status":"APPROVED"}""").build()
            else -> Response.status(404).build()
        }
        val upstream = mockk<UpstreamClient>()
        every { upstream.getToService(any(), any(), any(), any()) } returns
            Response.ok("""{"data":[${accountJson(account)}],"pagination":{"totalCount":1}}""").build()
        every { upstream.get(any(), any()) } answers { answer(firstArg()) }
        every { upstream.post(any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.post(any(), any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.post(any(), any(), any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.put(any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.put(any(), any(), any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.patch(any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.delete(any(), any()) } answers { answer(firstArg()) }
        return CustomerEdgeResource(
            upstream,
            mockk<EdgeAuditPublisher>(relaxed = true),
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
            accountServiceUrl = base
            cardIssuanceServiceUrl = base
            delegationServiceUrl = base
            scaServiceUrl = base
        }
    }

    private companion object {
        const val CREATED = 201
        const val INTERNAL = "internal wording"
    }
}

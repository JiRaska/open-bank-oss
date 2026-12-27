// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.openbank.customeredge.infrastructure.rest.CustomerCardView
import com.openbank.customeredge.infrastructure.rest.CustomerEdgeResource
import com.openbank.customeredge.infrastructure.rest.UpstreamClient
import com.openbank.customeredge.infrastructure.rest.inMemoryPaymentSessionStore
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.util.UUID

/** Every route that answers with a card passes the listed fields only, for own and delegated cards. */
class CustomerCardViewTest {
    private val mapper = ObjectMapper()
    private val party = UUID.randomUUID()
    private val delegate = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val card = UUID.randomUUID()
    private val sharedCard = UUID.randomUUID()
    private val otherAccount = UUID.randomUUID()
    private val sca = UUID.randomUUID().toString()
    private val base = "http://127.0.0.1:1"

    @Test
    fun `own and shared cards in the list carry the listed fields only`() {
        val cards = mapper.readTree(edge(cardJson("staff wording")).listCards().entity as String)
        assertThat(cards.map { it.path("id").textValue() }).containsExactly(card.toString(), sharedCard.toString())
        assertCustomerView(cards[0], SHOWN)
        assertCustomerView(cards[1], SHOWN - "partyId" - "accountId" + "sharedWithMe")
        assertThat(cards[1].path("sharedWithMe").booleanValue()).isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["freeze", "unfreeze", "block", "cancel", "limits", "controls", "issue", "issue-delegated"],
    )
    fun `every card action answers with the listed fields only`(route: String) {
        val edge = edge(cardJson("staff wording"))
        val answer = when (route) {
            "freeze" -> edge.freezeCard(card)

            "unfreeze" -> edge.unfreezeCard(card)

            "block" -> edge.blockCard(card)

            "cancel" -> edge.cancelCard(card, sca)

            "limits" -> edge.updateCardLimits(card, """{"dailyLimitMinorUnits":1,"monthlyLimitMinorUnits":2}""", null)

            "controls" -> edge.updateCardControls(
                card,
                """{"contactlessEnabled":true,"onlineEnabled":true,"atmEnabled":true,"abroadEnabled":true}""",
            )

            "issue" -> edge.issueCard("""{"accountId":"$account","cardType":"VIRTUAL"}""", null, sca)

            else -> edge.issueDelegatedCard(
                """{"accountId":"$account","granteePartyId":"$delegate","cardType":"VIRTUAL",""" +
                    """"dailyLimitMinorUnits":1,"monthlyLimitMinorUnits":2}""",
                null,
                sca,
            )
        }
        assertThat(answer.status).isEqualTo(OK)
        assertCustomerView(mapper.readTree(answer.entity as String), SHOWN)
    }

    @ParameterizedTest
    @ValueSource(strings = ["freeze", "unfreeze", "limits", "controls"])
    fun `an action on a card shared with the caller does not name its holder or account`(route: String) {
        val edge = edge(cardJson("staff wording"))
        val answer = when (route) {
            "freeze" -> edge.freezeCard(sharedCard)

            "unfreeze" -> edge.unfreezeCard(sharedCard)

            "limits" -> edge.updateCardLimits(
                sharedCard,
                """{"dailyLimitMinorUnits":1,"monthlyLimitMinorUnits":2}""",
                null,
            )

            else -> edge.updateCardControls(
                sharedCard,
                """{"contactlessEnabled":true,"onlineEnabled":true,"atmEnabled":true,"abroadEnabled":true}""",
            )
        }
        assertThat(answer.status).isEqualTo(OK)
        assertCustomerView(mapper.readTree(answer.entity as String), SHOWN - "partyId" - "accountId")
    }

    @ParameterizedTest
    @ValueSource(strings = ["LOST_OR_STOLEN", "CUSTOMER_REQUEST"])
    fun `a block by the customer keeps its reason and time`(reason: String) {
        val shown = CustomerCardView.project(mapper.readTree(cardJson(reason)) as ObjectNode)
        assertThat(shown.path("blockedReason").textValue()).isEqualTo(reason)
        assertThat(shown.path("blockedAt").textValue()).isEqualTo(BLOCKED_AT)
    }

    @ParameterizedTest
    @ValueSource(strings = ["SINGLE_USE_CONSUMED", "VALIDITY_EXPIRED", "LOST_OR_STOLEN", "CUSTOMER_CANCEL"])
    fun `a listed closure reason stays and does not bring back the time of a block by the bank`(closed: String) {
        val shown = CustomerCardView.project(mapper.readTree(cardJson("staff wording", closed = closed)) as ObjectNode)
        assertThat(shown.path("closedReason").textValue()).isEqualTo(closed)
        assertThat(shown.path("blockedReason").isNull).isTrue()
        assertThat(shown.path("blockedAt").isNull).isTrue()
    }

    @Test
    fun `a listed field with a nested document is left out`() {
        val shown = view("""{"id":"a","status":{"code":"BLOCKED","note":"x"},"productCode":["x"]}""")
        assertThat(shown).isEqualTo(mapper.readTree("""{"id":"a"}"""))
    }

    @Test
    fun `an answer that is not a card passes nothing`() {
        assertThat(view("\"text\"")).isEqualTo(mapper.readTree("{}"))
        assertThat(view("""["text",{"id":"a"}]""")).isEqualTo(mapper.readTree("""[{"id":"a"}]"""))
    }

    @Test
    fun `a refusal keeps its status and error body`() {
        val refusal = """{"error":"Card is not active","code":"CARD_NOT_ACTIVE"}"""
        val answer = CustomerCardView.of(mapper, Response.status(CONFLICT).entity(refusal).build())
        assertThat(answer.status).isEqualTo(CONFLICT)
        assertThat(answer.entity).isEqualTo(refusal)
    }

    private fun assertCustomerView(shown: JsonNode, fields: Set<String>) {
        assertThat(shown.fieldNames().asSequence().toSet()).isEqualTo(fields)
        assertThat(shown.path("status").textValue()).isEqualTo("BLOCKED")
        assertThat(shown.path("blockedReason").isNull).isTrue()
        assertThat(shown.path("blockedAt").isNull).isTrue()
        assertThat(shown.path("closedReason").isNull).isTrue()
    }

    @Test
    fun `nested card fields and structured entities cannot disclose internal data`() {
        val shown = view("""{"id":"card-1","status":{"review":"internal-marker"},"currency":"EUR"}""")
        assertThat(shown.path("id").asText()).isEqualTo("card-1")
        assertThat(shown.path("currency").asText()).isEqualTo("EUR")
        assertThat(shown.has("status")).isFalse()
        val structured = CustomerCardView.of(mapper, Response.ok(mapOf("status" to "internal-marker")).build())
        assertThat(structured.entity).isEqualTo("{}")
    }

    private fun view(json: String) =
        mapper.readTree(CustomerCardView.of(mapper, Response.ok(json).build()).entity as String)

    private fun cardJson(reason: String, id: UUID = card, closed: String = "A_REASON_ADDED_LATER") =
        """{"id":"$id","partyId":"$party","accountId":"$account","productCode":"P","cardType":"VIRTUAL",""" +
            """"network":"VISA","maskedPan":"**** 4242","cardholderName":"N","embossedName":"N",""" +
            """"expiryDate":"2030-01-01","status":"BLOCKED","dailyLimitMinorUnits":5,""" +
            """"monthlyLimitMinorUnits":9,"currency":"CZK","deliveryAddress":"Street 1","activatedAt":null,""" +
            """"blockedAt":"$BLOCKED_AT","blockedReason":"$reason","createdAt":"2026-01-01T00:00:00Z",""" +
            """"updatedAt":"$BLOCKED_AT","contactlessEnabled":true,"onlineEnabled":true,"atmEnabled":true,""" +
            """"abroadEnabled":true,"delegationGrantId":null,"delegated":false,"expiresAt":null,""" +
            """"closedReason":"$closed","riskNote":"added later","review":{"by":"staff"}}"""

    private fun edge(cardBody: String): CustomerEdgeResource {
        val grants = """[{"id":"g","status":"ACTIVE","resourceType":"CARD","resourceId":"$sharedCard",""" +
            """"capabilities":["CARD_VIEW"]},{"id":"h","status":"ACTIVE","resourceType":"ACCOUNT",""" +
            """"resourceId":"$account","grantorPartyId":"$party","capabilities":["ACCOUNT_INITIATE_PAYMENT"]}]"""
        val cardOfAnother = cardJson("staff wording", sharedCard)
            .replace(party.toString(), delegate.toString()).replace(account.toString(), otherAccount.toString())
        fun answer(url: String): Response = when {
            "/delegations/grantee/" in url -> Response.ok(grants).build()
            url.endsWith("/delegations/check") -> Response.ok("""{"granted":true}""").build()
            "/cards/party/" in url -> Response.ok("[$cardBody]").build()
            "/cards/$sharedCard" in url -> Response.ok(cardOfAnother).build()
            url.endsWith("/cards") || "/cards/" in url -> Response.ok(cardBody).build()
            "/accounts/$otherAccount" in url ->
                Response.ok("""{"id":"$otherAccount","partyId":"$delegate"}""").build()
            "/accounts/" in url -> Response.ok("""{"id":"$account","partyId":"$party"}""").build()
            "/parties/" in url -> Response.ok("""{"legalName":"N"}""").build()
            "/sca/" in url -> Response.ok("""{"status":"APPROVED"}""").build()
            else -> Response.status(404).build()
        }
        val upstream = mockk<UpstreamClient>()
        every { upstream.get(any(), any()) } answers { answer(firstArg()) }
        every { upstream.post(any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.post(any(), any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.post(any(), any(), any(), any(), any()) } answers { answer(firstArg()) }
        every { upstream.put(any(), any(), any(), any(), any()) } answers { answer(firstArg()) }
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
            partyServiceUrl = base
            productCatalogUrl = base
            scaServiceUrl = base
        }
    }

    private companion object {
        const val OK = 200
        const val CONFLICT = 409
        const val BLOCKED_AT = "2026-02-02T00:00:00Z"
        val SHOWN = setOf(
            "id", "partyId", "accountId", "productCode", "cardType", "network", "maskedPan", "cardholderName",
            "embossedName", "expiryDate", "status", "dailyLimitMinorUnits", "monthlyLimitMinorUnits", "currency",
            "activatedAt", "blockedAt", "blockedReason", "createdAt", "contactlessEnabled", "onlineEnabled",
            "atmEnabled", "abroadEnabled", "delegated", "delegationGrantId", "expiresAt", "closedReason",
        )
    }
}

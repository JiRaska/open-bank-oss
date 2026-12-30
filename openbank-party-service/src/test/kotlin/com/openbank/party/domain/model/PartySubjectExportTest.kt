// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.domain.model

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** The subject's documents carry named fields only. */
class PartySubjectExportTest {

    private val at = Instant.parse("2026-12-01T10:00:00Z")
    private val mapper = jacksonObjectMapper().findAndRegisterModules()

    private val clear = Party(
        id = UUID.randomUUID(), partyType = PartyType.INDIVIDUAL, status = PartyStatus.ACTIVE,
        legalName = "Jana Example", tradingName = null, dateOfBirth = "1990-01-01", nationality = "CZ",
        taxId = null, registrationNumber = null, email = "jana@example.test", phone = null, address = null,
        kycStatus = KycStatus.APPROVED, createdAt = at, updatedAt = at, amlStatus = AmlStatus.CLEARED,
        keycloakSub = "sub-marker", rcBlindIndex = "index-marker",
    )
    private val held = clear.copy(
        status = PartyStatus.SUSPENDED,
        amlStatus = AmlStatus.BLOCKED,
        pepFlag = true,
        pepCategory = "category-marker",
    )

    private val card = mapOf(
        "id" to "card-1",
        "status" to "ACTIVE",
        "maskedPan" to "**** 1111",
        "blockedReason" to null,
        "delegationGrantId" to null,
    )
    private val heldCard = card + mapOf(
        "status" to "BLOCKED",
        "blockedReason" to "reason-marker",
        "closedReason" to "closed-marker",
        "addedLater" to "later-marker",
    )

    private fun export(party: Party, card: Map<String, Any?>): JsonNode =
        mapper.valueToTree(PartySubjectExport(party, listOf(document(party)), listOf(card), null, at).toResponse())

    private fun document(party: Party) = PartyDocument(
        UUID.randomUUID(),
        party.id,
        DocumentType.PASSPORT,
        "X1",
        "CZ",
        null,
        null,
        at,
    )

    private fun paths(node: JsonNode, at: String = ""): Set<String> = when {
        node.isObject -> node.properties().flatMap { (k, v) -> paths(v, "$at/$k") + "$at/$k" }.toSet()
        node.isArray -> node.flatMap { paths(it, "$at[]") }.toSet()
        else -> emptySet()
    }

    @Test
    fun `both customers get the same sections and keys and the same notice`() {
        val a = export(clear, card)
        val b = export(held, heldCard)

        assertThat(paths(a)).isEqualTo(paths(b))
        assertThat(a["notice"]).isEqualTo(b["notice"])
        assertThat(a["notice"].fieldNames().asSequence().toList()).containsExactly("en", "cs")
    }

    @Test
    fun `nothing outside the named fields reaches the document`() {
        val text = export(held, heldCard).toString()

        assertThat(text).doesNotContain("-marker")
        assertThat(text).doesNotContain("amlStatus", "pepFlag", "riskLevel", "CLEARED", "keycloakSub")
    }

    @Test
    fun `the portability export writes the same named fields and no whole model`() {
        fun portable(p: Party): JsonNode = mapper.valueToTree(
            PartyPortabilityExport(p, listOf(document(p)), emptyList(), emptyList(), at).toResponse(),
        )

        assertThat(paths(portable(clear))).isEqualTo(paths(portable(held)))
        assertThat(portable(held).toString()).doesNotContain("-marker", "amlStatus", "pepFlag", "kycStatus")
        assertThat(portable(clear)["party"]["legalName"].asText()).isEqualTo("Jana Example")
        assertThat(portable(clear.copy(taxId = "synthetic-id"))["party"].path("taxId").asText("")).isEmpty()
    }

    @Test
    fun `the portability export says that it is limited only when a limit was reached`() {
        fun notice(accounts: List<PortabilityAccount>?): JsonNode = mapper.valueToTree<JsonNode>(
            PartyPortabilityExport(clear, emptyList(), accounts, emptyList(), at).toResponse(),
        )["limitNotice"]
        fun account(transactions: Int) = PortabilityAccount(
            "a-1",
            "X",
            "CZK",
            null,
            "ACTIVE",
            List(transactions) {
                PortabilityTransaction("t-$it", null, null, null, null, null, null, null, null, null)
            },
        )

        assertThat(notice(null).isNull).isTrue()
        assertThat(notice(List(49) { account(199) }).isNull).isTrue()
        assertThat(notice(List(50) { account(0) })["en"].asText()).contains("50 accounts", "200 transactions")
        assertThat(notice(listOf(account(200)))["cs"].asText()).contains("50", "200")
    }

    @Test
    fun `the complete record names every section it could not read`() {
        val unread = KycSection(case = null, readable = false)

        assertThat(
            PartyGdprExport(clear, emptyList(), at, unread, null).missingSections,
        ).containsExactly("kyc", "cards")
        assertThat(PartyGdprExport(clear, emptyList(), at, unread).missingSections).containsExactly("kyc")
        assertThat(PartyGdprExport(clear, emptyList(), at).missingSections).isEmpty()
    }

    @Test
    fun `the portability export names the sections it could not read`() {
        fun portable(accounts: List<PortabilityAccount>?, cards: List<PortabilityCard>?): JsonNode =
            mapper.valueToTree(PartyPortabilityExport(clear, emptyList(), accounts, cards, at).toResponse())
        fun missing(json: JsonNode) = json["missingSections"].map { it.asText() }
        val unread = PortabilityAccount("a-1", "X", "CZK", null, "ACTIVE", transactions = null)

        val outage = portable(null, null)
        assertThat(missing(outage)).containsExactly("accounts", "cards")
        assertThat(outage["accounts"].isNull && outage["cards"].isNull).isTrue()

        val partial = portable(listOf(unread, unread.copy(transactions = emptyList())), emptyList())
        assertThat(missing(partial)).containsExactly("transactions")
        assertThat(partial["accounts"][0]["transactions"].isNull).isTrue()
        assertThat(partial["accounts"][1]["transactions"].isArray).isTrue()

        val nothingHeld = portable(emptyList(), emptyList())
        assertThat(missing(nothingHeld)).isEmpty()
        assertThat(nothingHeld["accounts"].isArray && nothingHeld["cards"].isArray).isTrue()
    }

    @Test
    fun `nested values under listed card fields cannot disclose internal data`() {
        val nested = card + mapOf(
            "status" to mapOf("code" to "BLOCKED", "review" to "internal-marker"),
            "currency" to listOf("EUR", "internal-marker"),
            "dailyLimitMinorUnits" to 12345,
            "onlineEnabled" to true,
        )
        val shown = export(clear, nested)["cards"][0]
        assertThat(shown["status"].isNull).isTrue()
        assertThat(shown["currency"].isNull).isTrue()
        assertThat(shown["dailyLimitMinorUnits"].asInt()).isEqualTo(12345)
        assertThat(shown["onlineEnabled"].asBoolean()).isTrue()
        assertThat(shown.toString()).doesNotContain("internal-marker")
    }

    @Test
    fun `a reason the customer gave for blocking a card is shown`() {
        val own = export(clear, card + ("blockedReason" to "LOST_OR_STOLEN"))
        assertThat(own["cards"][0]["blockedReason"].asText()).isEqualTo("LOST_OR_STOLEN")
    }

    @Test
    fun `how a card ended is shown and any other closure reason is left empty`() {
        fun closed(reason: String?) = export(clear, card + ("closedReason" to reason))["cards"][0]["closedReason"]

        listOf("SINGLE_USE_CONSUMED", "VALIDITY_EXPIRED", "LOST_OR_STOLEN", "CUSTOMER_CANCEL").forEach {
            assertThat(closed(it).asText()).isEqualTo(it)
        }
        assertThat(closed("A_REASON_ADDED_LATER").isNull && closed(null).isNull).isTrue()
    }

    @Test
    fun `a closed or merged party gives one document`() {
        listOf(PartyStatus.CLOSED, PartyStatus.MERGED).forEach { status ->
            val documents = KycStatus.entries.flatMap { kyc ->
                AmlStatus.entries.map { aml ->
                    val party = clear.copy(status = status, kycStatus = kyc, amlStatus = aml, pepFlag = true)
                    export(party.copy(updatedAt = at.plusSeconds(9)), card).toString()
                }
            }.toSet()
            assertThat(documents).hasSize(1)
            val subject = mapper.readTree(documents.single())["subject"]
            assertThat(subject["kycStatus"].asText()).isEqualTo("NOT_STARTED")
            assertThat(subject["nextStep"].isNull).isTrue()
        }
    }

    @Test
    fun `an address is written field by field`() {
        val address = Address("Street 1", null, "Praha", "11000", "CZ")
        assertThat(clear.copy(address = address).subjectView()["address"]).isEqualTo(
            mapOf(
                "line1" to "Street 1",
                "line2" to null,
                "city" to "Praha",
                "postalCode" to "11000",
                "countryCode" to "CZ",
            ),
        )
    }

    @Test
    fun `the answers the customer gave are included without the conclusions drawn from them`() {
        val profile = PartyAmlProfile(
            partyId = clear.id,
            version = 1,
            declaration = AmlProfileDeclaration(
                purposes = setOf(AccountPurpose.entries.first()), purposeNote = "my note",
                incomeSources = setOf(IncomeSource.entries.first()), incomeNote = null,
                occupation = Occupation.entries.first(), occupationNote = null,
                expectedMonthlyTurnover = ExpectedMonthlyTurnover.entries.first(), cashIntensive = true,
                pep = PepDeclaration(false, null, null), taxResidencies = listOf(TaxResidency("CZ", null)),
                usPerson = false, truthful = true,
            ),
            riskFactors = listOf(AmlRiskFactor.CASH_INTENSIVE),
            declaredAt = at,
            declaredBy = "actor-marker",
        )
        val json: JsonNode = mapper.valueToTree(
            PartySubjectExport(clear, emptyList(), emptyList(), profile, at).toResponse(),
        )

        assertThat(json["declaration"]["purposeNote"].asText()).isEqualTo("my note")
        assertThat(json.toString()).doesNotContain("riskFactors", "eddRequired", "actor-marker")
        assertThat(paths(json["declaration"]).filterNot { "[]" in it }.toSet())
            .isEqualTo(paths(export(clear, card)["declaration"]))
    }

    @Test
    fun `the export shows one overall verification state`() {
        fun state(status: PartyStatus, kyc: KycStatus) =
            clear.copy(status = status, kycStatus = kyc).let { it.customerKycStatus to it.customerNextStep }

        val open = KycStatus.entries - KycStatus.EXPIRED

        assertThat(KycStatus.entries.map { state(PartyStatus.SUSPENDED, it) }.toSet())
            .containsExactly(KycStatus.IN_PROGRESS to "CONTACT_BANK")
        assertThat(open.map { state(PartyStatus.PENDING_KYC, it) }.toSet())
            .containsExactly(KycStatus.IN_PROGRESS to null)
        assertThat(KycStatus.entries.map { state(PartyStatus.ACTIVE, it) }.toSet())
            .containsExactly(KycStatus.APPROVED to null)
    }

    @Test
    fun `a verification that only ran out keeps its own state and does not send the customer to the bank`() {
        val expired = clear.copy(status = PartyStatus.PENDING_KYC, kycStatus = KycStatus.EXPIRED)

        assertThat(expired.customerKycStatus).isEqualTo(KycStatus.EXPIRED)
        assertThat(expired.customerNextStep).isNull()
    }

    @Test
    fun `a suspended customer gets one document`() {
        val causes = listOf(
            clear.copy(status = PartyStatus.SUSPENDED, amlStatus = AmlStatus.BLOCKED),
            clear.copy(status = PartyStatus.SUSPENDED, kycStatus = KycStatus.REJECTED),
            clear.copy(status = PartyStatus.SUSPENDED, kycStatus = KycStatus.EXPIRED, updatedAt = at.plusSeconds(9)),
        )
        assertThat(causes.map { export(it, card).toString() }.toSet()).hasSize(1)
    }

    @Test
    fun `cards that could not be read are named as missing and not shown as none`() {
        val json: JsonNode = mapper.valueToTree(
            PartySubjectExport(clear, emptyList(), null, null, at).toResponse(),
        )
        assertThat(json["cards"].isNull).isTrue()
        assertThat(json["missingSections"].map { it.asText() }).containsExactly("cards")
        assertThat(export(clear, card)["missingSections"]).isEmpty()
    }
}

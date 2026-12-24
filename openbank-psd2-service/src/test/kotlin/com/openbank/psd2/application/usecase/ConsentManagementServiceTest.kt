// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.AuthorisationQuery
import com.openbank.psd2.application.port.`in`.CreateConsentCommand
import com.openbank.psd2.application.port.`in`.DeleteConsentCommand
import com.openbank.psd2.application.port.`in`.GetConsentQuery
import com.openbank.psd2.application.port.`in`.ScaStatusOb
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.ConsentAuthorisationStore
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.LinkedAccount
import com.openbank.psd2.application.port.out.NewConsent
import com.openbank.psd2.application.port.out.PsuApprovalClient
import com.openbank.psd2.application.port.out.PsuDecision
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.ConsentStatusOb
import com.openbank.psd2.domain.model.ObAccess
import com.openbank.psd2.domain.model.ObAccountRef
import com.openbank.psd2.domain.model.ObConsentRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class ConsentManagementServiceTest {

    private val today = LocalDate.of(2024, 1, 15)
    private val consents = mockk<ConsentServiceClient>(relaxUnitFun = true)
    private val accounts = mockk<AccountServiceClient>()
    private val approvals = mockk<PsuApprovalClient>()
    private val store = object : ConsentAuthorisationStore {
        val rows = mutableListOf<Pair<String, UUID>>()
        override suspend fun add(consentId: String, challengeId: UUID) {
            rows.add(0, consentId to challengeId)
        }
        override suspend fun of(consentId: String) = rows.filter { it.first == consentId }.map { it.second }
    }
    private val service = ConsentManagementService(
        consents,
        accounts,
        approvals,
        store,
        Clock.fixed(Instant.parse("2024-01-15T10:00:00Z"), ZoneOffset.UTC),
    )

    private val challenge = UUID.fromString("22222222-2222-4222-8222-222222222222")
    private val own = GetConsentQuery(CONSENT, TPP)

    private fun ref(iban: String?) = ObAccountRef(iban, null, null, null, null, "CZK")

    private fun access(vararg ibans: String?) =
        ObAccess(accounts = ibans.map(::ref), balances = null, transactions = null, additionalInformation = null)

    private fun command(access: ObAccess, validUntil: LocalDate = today.plusDays(30)) =
        CreateConsentCommand(TPP, "Synthetic Pay", ObConsentRequest(access, true, validUntil, 4), null, "req-1")

    private fun account(owner: String, open: Boolean = true) =
        LinkedAccount(UUID.randomUUID(), IBAN, owner, "CZK", "CURRENT", null, open)

    private fun consent(status: String) = ConsentSnapshot(
        consentId = CONSENT,
        partyId = PARTY,
        granteeId = TPP,
        granteeType = "TPP",
        status = status,
        scopes = setOf("ACCOUNTS_READ"),
        accountIbans = listOf(IBAN),
        validTo = OffsetDateTime.parse("2024-03-01T00:00:00Z"),
    )

    private fun pendingWith(decision: PsuDecision, after: String) {
        store.rows += CONSENT to challenge
        coEvery { consents.getConsent(CONSENT) } returnsMany listOf(consent("PENDING_SCA"), consent(after))
        coEvery { approvals.spendConsentApproval(challenge, PARTY, CONSENT) } returns decision
    }

    @Test
    fun `the bank names the owner, and the owner is asked`(): Unit = runBlocking {
        val asked = slot<NewConsent>()
        coEvery { accounts.findByIban(IBAN) } returns account(PARTY)
        coEvery { consents.createConsent(capture(asked)) } returns CONSENT
        coEvery { approvals.requestConsentApproval(PARTY, CONSENT) } returns challenge

        val created = service.createConsent(command(access(IBAN), today.plusDays(400)))

        assertThat(asked.captured.partyId).isEqualTo(PARTY)
        assertThat(asked.captured.accountIbans).containsExactly(IBAN)
        assertThat(asked.captured.scopes).containsExactly("ACCOUNTS_READ")
        assertThat(asked.captured.requestId).isEqualTo("req-1")
        assertThat(asked.captured.validUntil).isEqualTo(today.plusDays(89))
        assertThat(created.consentStatus).isEqualTo(ConsentStatusOb.RECEIVED)
        assertThat(created.links.scaStatus).isEqualTo("/v1/consents/$CONSENT/authorisations/$challenge")
        assertThat(store.of(CONSENT)).containsExactly(challenge)
    }

    @Test
    fun `accounts that are unknown, closed or of two owners create nothing`() {
        coEvery { accounts.findByIban(IBAN) } returns account(PARTY)
        coEvery { accounts.findByIban("unknown") } returns null
        coEvery { accounts.findByIban("closed") } returns account(PARTY, open = false)
        coEvery { accounts.findByIban("foreign") } returns account("party-2")

        listOf(access("unknown"), access("closed"), access(IBAN, "unknown"), access(IBAN, "foreign")).forEach {
            assertThatThrownBy { runBlocking { service.createConsent(command(it)) } }
                .describedAs("%s", it)
                .isInstanceOf(Psd2RequestFormatException::class.java)
                .hasMessage("The accounts cannot be used together")
        }
        coVerify(exactly = 0) { consents.createConsent(any()) }
    }

    @Test
    fun `a request that would be granted wider than asked, or names no account, is refused`() {
        val nothing = ObAccess(accounts = null, balances = null, transactions = null, additionalInformation = null)
        listOf(
            nothing,
            access(),
            access(null as String?),
            access(IBAN).copy(balances = listOf(ref("another"))),
        ).forEach {
            assertThatThrownBy { runBlocking { service.createConsent(command(it)) } }
                .describedAs("%s", it)
                .isInstanceOf(Psd2RequestFormatException::class.java)
        }
        assertThatThrownBy { runBlocking { service.createConsent(command(access(IBAN), today.minusDays(1))) } }
            .isInstanceOf(Psd2RequestFormatException::class.java)
    }

    @Test
    fun `a null JSON array element is a 400 and not an NPE`() {
        // #7867: Jackson null-checks constructor parameters but not collection elements.
        val withNull = access(IBAN).copy(accounts = listOf(ref(IBAN), null))

        assertThatThrownBy { runBlocking { service.createConsent(command(withNull)) } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("access.accounts[1]")
    }

    @Test
    fun `an approval makes the consent valid, a refusal rejects it`(): Unit = runBlocking {
        pendingWith(PsuDecision.APPROVED, after = "ACTIVE")
        assertThat(service.getConsentStatus(own)).isEqualTo(ConsentStatusOb.VALID)
        coVerify(exactly = 1) { consents.activateConsent(CONSENT, challenge) }

        store.rows.clear()
        pendingWith(PsuDecision.REFUSED, after = "REJECTED")
        assertThat(service.getConsentStatus(own)).isEqualTo(ConsentStatusOb.REJECTED)
        coVerify(exactly = 1) { consents.rejectConsent(CONSENT, any()) }
    }

    @Test
    fun `an undecided or expired challenge changes nothing`(): Unit = runBlocking {
        listOf(PsuDecision.PENDING, PsuDecision.EXPIRED).forEach {
            store.rows.clear()
            pendingWith(it, after = "PENDING_SCA")
            assertThat(service.getConsentStatus(own)).describedAs("%s", it).isEqualTo(ConsentStatusOb.RECEIVED)
        }
        coVerify(exactly = 0) { consents.activateConsent(any(), any()) }
        coVerify(exactly = 0) { consents.rejectConsent(any(), any()) }
    }

    @Test
    fun `a spent challenge is put to consent-service, whose verdict stands`(): Unit = runBlocking {
        pendingWith(PsuDecision.NOT_SPENDABLE, after = "PENDING_SCA")
        assertThat(service.getConsentStatus(own)).isEqualTo(ConsentStatusOb.RECEIVED)

        store.rows.clear()
        pendingWith(PsuDecision.NOT_SPENDABLE, after = "ACTIVE")
        assertThat(service.getConsentStatus(own)).isEqualTo(ConsentStatusOb.VALID)
    }

    @Test
    fun `an unreachable approval service is an outage, never a status`() {
        store.rows += CONSENT to challenge
        coEvery { consents.getConsent(CONSENT) } returns consent("PENDING_SCA")
        coEvery { approvals.spendConsentApproval(any(), any(), any()) } throws UpstreamUnavailableException("sca")

        assertThatThrownBy { runBlocking { service.getConsentStatus(own) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
    }

    @Test
    fun `an authorisation is visible to its own consent only`(): Unit = runBlocking {
        pendingWith(PsuDecision.PENDING, after = "PENDING_SCA")
        assertThat(service.getAuthorisation(AuthorisationQuery(CONSENT, "$challenge", TPP)).scaStatus)
            .isEqualTo(ScaStatusOb.STARTED)

        assertThatThrownBy {
            runBlocking { service.getAuthorisation(AuthorisationQuery(CONSENT, "${UUID.randomUUID()}", TPP)) }
        }.isInstanceOf(AuthorisationNotFoundException::class.java)
    }

    @Test
    fun `a new authorisation is started only for a consent that still waits`(): Unit = runBlocking {
        val next = UUID.randomUUID()
        pendingWith(PsuDecision.EXPIRED, after = "PENDING_SCA")
        coEvery { approvals.requestConsentApproval(PARTY, CONSENT) } returns next
        assertThat(service.startAuthorisation(own).authorisationId).isEqualTo(next)

        coEvery { consents.getConsent(CONSENT) } returns consent("ACTIVE")
        assertThatThrownBy { runBlocking { service.startAuthorisation(own) } }
            .isInstanceOf(ConsentNotPendingException::class.java)
        coVerify(exactly = 1) { approvals.requestConsentApproval(any(), any()) }
    }

    @Test
    fun `deleting ends a consent once, whatever its state`(): Unit = runBlocking {
        listOf("ACTIVE", "PENDING_SCA", "REVOKED", "REJECTED", "EXPIRED").forEach {
            coEvery { consents.getConsent(CONSENT) } returns consent(it)
            service.deleteConsent(DeleteConsentCommand(CONSENT, TPP))
        }
        coVerify(exactly = 1) { consents.revokeConsent(consent("ACTIVE")) }
        coVerify(exactly = 1) { consents.rejectConsent(CONSENT, any()) }
    }

    @Test
    fun `another TPP can neither read, authorise nor delete the consent`() {
        coEvery { consents.getConsent(CONSENT) } returns consent("PENDING_SCA")
        val foreign = GetConsentQuery(CONSENT, "tpp-2")
        listOf<suspend () -> Unit>(
            { service.getConsent(foreign) },
            { service.getConsentStatus(foreign) },
            { service.startAuthorisation(foreign) },
            { service.getAuthorisation(AuthorisationQuery(CONSENT, "$challenge", "tpp-2")) },
            { service.deleteConsent(DeleteConsentCommand(CONSENT, "tpp-2")) },
        ).forEach {
            assertThatThrownBy { runBlocking { it() } }.isInstanceOf(ConsentUnauthorizedException::class.java)
        }
        coVerify(exactly = 0) { approvals.requestConsentApproval(any(), any()) }
        coVerify(exactly = 0) { consents.rejectConsent(any(), any()) }
    }

    @Test
    fun `every upstream status has its own equivalent, and an unknown one is an outage`(): Unit = runBlocking {
        mapOf(
            "ACTIVE" to ConsentStatusOb.VALID,
            "PENDING_SCA" to ConsentStatusOb.RECEIVED,
            "REVOKED" to ConsentStatusOb.REVOKED_BY_PSU,
            "EXPIRED" to ConsentStatusOb.EXPIRED,
            "REJECTED" to ConsentStatusOb.REJECTED,
            "SUPERSEDED" to ConsentStatusOb.TERMINATED_BY_ASPSP,
        ).forEach { (upstream, expected) ->
            coEvery { consents.getConsent(CONSENT) } returns consent(upstream)
            assertThat(service.getConsentStatus(own)).isEqualTo(expected)
        }
        coEvery { consents.getConsent(CONSENT) } returns consent("SOMETHING_NEW")
        assertThatThrownBy { runBlocking { service.getConsentStatus(own) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
    }

    @Test
    fun `getConsent reports what consent-service holds`(): Unit = runBlocking {
        coEvery { consents.getConsent(CONSENT) } returns consent("ACTIVE")

        val result = service.getConsent(own)

        assertThat(result.access.accounts?.map { it?.iban }).containsExactly(IBAN)
        assertThat(result.access.balances).isNull()
        assertThat(result.access.transactions).isNull()
        assertThat(result.validUntil).isEqualTo(LocalDate.of(2024, 3, 1))
    }

    private companion object {
        const val CONSENT = "11111111-1111-4111-8111-111111111111"
        const val TPP = "tpp-1"
        const val PARTY = "party-1"
        const val IBAN = "CZ6508000000192000145399"
    }
}

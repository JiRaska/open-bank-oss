// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.application.usecase

import com.openbank.psd2.application.port.`in`.GetPaymentStatusQuery
import com.openbank.psd2.application.port.`in`.InitiatePaymentCommand
import com.openbank.psd2.application.port.`in`.PaymentAuthorisationQuery
import com.openbank.psd2.application.port.`in`.ScaStatusOb
import com.openbank.psd2.application.port.out.AccountServiceClient
import com.openbank.psd2.application.port.out.ClaimedInitiation
import com.openbank.psd2.application.port.out.ConsentServiceClient
import com.openbank.psd2.application.port.out.LinkedAccount
import com.openbank.psd2.application.port.out.PayerDirectory
import com.openbank.psd2.application.port.out.PaymentInitiationStore
import com.openbank.psd2.application.port.out.PaymentRails
import com.openbank.psd2.application.port.out.PsuApprovalClient
import com.openbank.psd2.application.port.out.PsuDecision
import com.openbank.psd2.application.port.out.RailAnswer
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.domain.model.DomesticCzPayment
import com.openbank.psd2.domain.model.Initiation
import com.openbank.psd2.domain.model.InitiationState
import com.openbank.psd2.domain.model.ObAccountRef
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.Payer
import com.openbank.psd2.domain.model.PaymentInitiation
import com.openbank.psd2.domain.model.PaymentProduct
import com.openbank.psd2.domain.model.PaymentStatus
import com.openbank.psd2.domain.model.SipoPayment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

class PaymentInitiationServiceTest {
    private val accounts = mockk<AccountServiceClient>()
    private val payers = mockk<PayerDirectory>()
    private val consents = mockk<ConsentServiceClient>()
    private val approvals = mockk<PsuApprovalClient>()
    private val rails = mockk<PaymentRails>()
    private val clock = Clock.fixed(Instant.parse("2026-12-24T10:00:00Z"), ZoneOffset.UTC)
    private val store = MemoryStore(clock)
    private val payer = PayerResolver(accounts, payers)
    private val service = service()

    private fun service(switch: String = "true", sepa: String = "true") = PaymentInitiationService(
        store,
        payer,
        consents,
        approvals,
        rails,
        clock,
        PaymentInitiationSwitch(switch, sepa),
    )

    @BeforeEach
    fun upstreams() {
        coEvery { accounts.findByIban(DEBTOR) } returns ACCOUNT
        coEvery { payers.nameOf("party-1") } returns "Synthetic Payer"
        coEvery { approvals.requestPaymentApproval(any()) } returns CHALLENGE
        coEvery { rails.submit(any()) } returns RailAnswer.Accepted(RAIL_ID)
        coEvery { rails.find(any()) } returns null
        coEvery { rails.status(any(), RAIL_ID) } returns PaymentStatus.ACSC
    }

    @Test
    fun `nothing reaches the rail before the PSU approves`() {
        decide(PsuDecision.PENDING)
        val id = initiate()

        assertThat(status(id)).isEqualTo(PaymentStatus.RCVD)
        assertThat(authorisation(id)).isEqualTo(ScaStatusOb.STARTED)
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `an approved payment is sent once and its status comes from the rail`() {
        decide(PsuDecision.APPROVED)
        val id = initiate()

        assertThat(status(id)).isEqualTo(PaymentStatus.ACSC)
        coEvery { rails.status(any(), RAIL_ID) } returns PaymentStatus.PDNG
        assertThat(status(id)).isEqualTo(PaymentStatus.PDNG)
        coVerify(exactly = 1) { rails.submit(any()) }
        coVerify(exactly = 1) { approvals.spendPaymentApproval(any(), any()) }
    }

    @Test
    fun `refused, expired and already spent approvals pay nothing`() {
        listOf(PsuDecision.REFUSED, PsuDecision.EXPIRED, PsuDecision.NOT_SPENDABLE).forEach { decision ->
            decide(decision)
            val id = initiate(requestId = decision.name)

            assertThat(status(id)).describedAs(decision.name).isEqualTo(PaymentStatus.RJCT)
            assertThat(authorisation(id)).isEqualTo(ScaStatusOb.FAILED)
        }
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `only the exact value true lets a third party initiate a payment`() {
        val command = InitiatePaymentCommand(TPP, null, PaymentProduct.DOMESTIC_CZ, domestic(), "request-1")
        listOf("false", "", "TRUE", "1", "yes", "on", " true").forEach { value ->
            assertThatThrownBy { runBlocking { service(value).initiatePayment(command) } }
                .describedAs(value).isInstanceOf(PaymentInitiationUnavailableException::class.java)
        }
        assertThat(store.rows).isEmpty()
        coVerify(exactly = 0) { approvals.requestPaymentApproval(any()) }
    }

    @Test
    fun `the SEPA products need their own switch, and domestic payments do not`() {
        decide(PsuDecision.PENDING)
        listOf(PaymentProduct.SEPA_CREDIT_TRANSFERS, PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS).forEach { product ->
            val command = InitiatePaymentCommand(TPP, null, product, sepa("EUR"), "request-$product")
            assertThatThrownBy { runBlocking { service(sepa = "false").initiatePayment(command) } }
                .describedAs("%s", product).isInstanceOf(PaymentInitiationUnavailableException::class.java)
        }
        assertThat(store.rows).isEmpty()

        val domestic = InitiatePaymentCommand(TPP, null, PaymentProduct.DOMESTIC_CZ, domestic(), "request-1")
        runBlocking { service(sepa = "false").initiatePayment(domestic) }
        assertThat(store.rows).hasSize(1)
    }

    @Test
    fun `switched off, an approval is not spent and nothing is sent`() {
        decide(PsuDecision.APPROVED)
        val id = initiate()

        runBlocking { service("false").advance(UUID.fromString(id)) }

        assertThat(store.state(id)).isEqualTo(InitiationState.AWAITING_PSU)
        coVerify(exactly = 0) { approvals.spendPaymentApproval(any(), any()) }
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `switched off, an earlier attempt is looked up but not repeated`() {
        decide(PsuDecision.APPROVED)
        coEvery { rails.submit(any()) } throws UpstreamUnavailableException("payment rail")
        val id = initiate()
        assertThatThrownBy { status(id) }.isInstanceOf(UpstreamUnavailableException::class.java)

        runBlocking { service("false").advance(UUID.fromString(id)) }
        assertThat(store.state(id)).isEqualTo(InitiationState.APPROVED)

        coEvery { rails.find(any()) } returns RAIL_ID
        runBlocking { service("false").advance(UUID.fromString(id)) }
        assertThat(store.state(id)).isEqualTo(InitiationState.SUBMITTED)
        coVerify(exactly = 1) { rails.submit(any()) }
    }

    @Test
    fun `an unknown result stays unknown until the rail answers`() {
        decide(PsuDecision.APPROVED)
        coEvery { rails.submit(any()) } throws UpstreamUnavailableException("payment rail")
        val id = initiate()

        assertThatThrownBy { status(id) }.isInstanceOf(UpstreamUnavailableException::class.java)
        assertThat(store.state(id)).isEqualTo(InitiationState.APPROVED)

        // The first attempt may have paid, so a refusal now must not be reported as "not paid".
        coEvery { rails.submit(any()) } returns RailAnswer.Refused
        assertThatThrownBy { status(id) }.isInstanceOf(UpstreamUnavailableException::class.java)
        assertThat(store.state(id)).isEqualTo(InitiationState.APPROVED)

        coEvery { rails.submit(any()) } returns RailAnswer.Accepted(RAIL_ID)
        assertThat(status(id)).isEqualTo(PaymentStatus.ACSC)
        coVerify(exactly = 1) { approvals.spendPaymentApproval(any(), any()) }
    }

    @Test
    fun `a payment the rail refuses at once is rejected`() {
        decide(PsuDecision.APPROVED)
        coEvery { rails.submit(any()) } returns RailAnswer.Refused

        assertThat(status(initiate())).isEqualTo(PaymentStatus.RJCT)
    }

    @Test
    fun `a refusal does not hide a payment that the rail holds`() {
        decide(PsuDecision.APPROVED)
        coEvery { rails.submit(any()) } returns RailAnswer.Refused
        coEvery { rails.find(any()) } returns RAIL_ID

        assertThat(status(initiate())).isEqualTo(PaymentStatus.ACSC)
    }

    @Test
    fun `while another caller advances the payment nobody else touches it`() {
        decide(PsuDecision.APPROVED)
        val id = initiate()
        store.locked = true

        assertThat(status(id)).isEqualTo(PaymentStatus.RCVD)
        coVerify(exactly = 0) { approvals.spendPaymentApproval(any(), any()) }
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `a repeated request is the same payment, and a different one under its id is refused`() {
        decide(PsuDecision.PENDING)
        val first = initiate()

        assertThat(initiate()).isEqualTo(first)
        assertThatThrownBy { initiate(payment = domestic(amount = "9999.00")) }
            .isInstanceOf(PaymentRequestReusedException::class.java)
        coVerify(exactly = 1) { approvals.requestPaymentApproval(any()) }
        assertThat(initiate(tpp = "other-tpp")).describedAs("the request id belongs to one TPP").isNotEqualTo(first)
    }

    @Test
    fun `a repeated request asks the PSU when the first one could not`() {
        coEvery { approvals.requestPaymentApproval(any()) } throws UpstreamUnavailableException("sca-service")
        assertThatThrownBy { initiate() }.isInstanceOf(UpstreamUnavailableException::class.java)

        coEvery { approvals.requestPaymentApproval(any()) } returns CHALLENGE
        initiate()

        assertThat(store.rows).hasSize(1)
    }

    @Test
    fun `another TPP, another product and an unknown id are all unknown`() {
        decide(PsuDecision.APPROVED)
        val id = initiate()

        listOf(
            GetPaymentStatusQuery(id, "other-tpp", PaymentProduct.DOMESTIC_CZ),
            GetPaymentStatusQuery(id, TPP, PaymentProduct.SEPA_CREDIT_TRANSFERS),
            GetPaymentStatusQuery("${UUID.randomUUID()}", TPP, PaymentProduct.DOMESTIC_CZ),
            GetPaymentStatusQuery("not-a-uuid", TPP, PaymentProduct.DOMESTIC_CZ),
        ).forEach { query ->
            assertThatThrownBy { runBlocking { service.getPaymentStatus(query) } }
                .isInstanceOf(PaymentNotFoundException::class.java)
        }
        assertThatThrownBy { authorisation(id, "${UUID.randomUUID()}") }
            .isInstanceOf(AuthorisationNotFoundException::class.java)
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `a named consent must allow the payment, and none is needed`() {
        decide(PsuDecision.PENDING)
        coEvery { consents.validateConsent("c-1", TPP, "DOMESTIC_PAYMENT_INITIATE", DEBTOR) } returns false

        assertThatThrownBy { initiate(consent = "c-1") }.isInstanceOf(ConsentUnauthorizedException::class.java)
        assertThat(store.rows).isEmpty()

        initiate(consent = null)
        assertThat(store.rows).hasSize(1)
    }

    @Test
    fun `an unknown, closed or frozen account and a payer who may not pay alone get one and the same answer`() {
        val closed = ACCOUNT.copy(open = false, debitable = false)
        val frozen = ACCOUNT.copy(debitable = false)
        val answers = listOf<() -> Unit>(
            { coEvery { accounts.findByIban(DEBTOR) } returns null },
            { coEvery { accounts.findByIban(DEBTOR) } returns closed },
            { coEvery { accounts.findByIban(DEBTOR) } returns frozen },
            {
                coEvery { accounts.findByIban(DEBTOR) } returns ACCOUNT
                coEvery { payers.nameOf("party-1") } returns null
            },
        ).map { arrange ->
            arrange()
            runCatching { initiate() }.exceptionOrNull()
        }

        assertThat(answers).allMatch { it is Psd2RequestFormatException }
        assertThat(answers.map { it?.message }.toSet()).hasSize(1)
        assertThat(store.rows).isEmpty()
    }

    @Test
    fun `when nobody knows whether the account may pay, nothing is asked, spent or refused`() {
        decide(PsuDecision.APPROVED)
        val id = initiate()
        coEvery { accounts.findByIban(DEBTOR) } returns ACCOUNT.copy(debitable = null)

        assertThatThrownBy { status(id) }.isInstanceOf(UpstreamUnavailableException::class.java)
        assertThat(store.state(id)).isEqualTo(InitiationState.AWAITING_PSU)
        assertThatThrownBy { initiate(requestId = "request-2") }.isInstanceOf(UpstreamUnavailableException::class.java)
        assertThat(store.rows).hasSize(1)
        coVerify(exactly = 0) { approvals.spendPaymentApproval(any(), any()) }
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `a third party that has asked too often records nothing and asks nobody`() {
        store.full = true

        assertThatThrownBy { initiate() }.isInstanceOf(ApprovalRequestsExceededException::class.java)
        assertThat(store.rows).isEmpty()
        coVerify(exactly = 0) { approvals.requestPaymentApproval(any()) }
    }

    @Test
    fun `an account that can no longer pay when the PSU approves is not debited`() {
        listOf(
            ACCOUNT.copy(debitable = false),
            ACCOUNT.copy(partyId = "party-2"),
            ACCOUNT.copy(id = UUID.randomUUID()),
            null,
        ).forEachIndexed { index, now ->
            coEvery { accounts.findByIban(DEBTOR) } returns ACCOUNT
            coEvery { payers.nameOf("party-2") } returns "Somebody Else"
            decide(PsuDecision.APPROVED)
            val id = initiate(requestId = "standing-$index")
            coEvery { accounts.findByIban(DEBTOR) } returns now

            assertThat(status(id)).describedAs("%s", now).isEqualTo(PaymentStatus.RJCT)
        }
        coVerify(exactly = 0) { approvals.spendPaymentApproval(any(), any()) }
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `created, answer lost, account frozen - the retry returns the real payment`() {
        val id = initiateAndLoseTheAnswer()
        coEvery { rails.find(any()) } returns RAIL_ID
        coEvery { accounts.findByIban(DEBTOR) } returns ACCOUNT.copy(debitable = false)

        assertThat(status(id)).isEqualTo(PaymentStatus.ACSC)
        assertThat(store.rows.getValue(UUID.fromString(id)).railPaymentId).isEqualTo(RAIL_ID)
        coVerify(exactly = 1) { rails.submit(any()) }
    }

    @Test
    fun `nothing created and the account frozen - refused only once the attempt cannot arrive any more`() {
        val id = initiateAndLoseTheAnswer()
        coEvery { accounts.findByIban(DEBTOR) } returns ACCOUNT.copy(debitable = false)
        assertThat(status(id)).isEqualTo(PaymentStatus.PDNG)

        store.sentAt = clock.instant().minus(Duration.ofMinutes(11))
        assertThat(status(id)).isEqualTo(PaymentStatus.RJCT)
        coVerify(exactly = 1) { rails.submit(any()) }
    }

    @Test
    fun `while the earlier attempt cannot be looked up nothing is sent and no result is claimed`() {
        val id = initiateAndLoseTheAnswer()
        store.sentAt = clock.instant().minus(Duration.ofMinutes(11))
        coEvery { rails.find(any()) } throws UpstreamUnavailableException("payment rail")
        coEvery { accounts.findByIban(DEBTOR) } returns ACCOUNT.copy(debitable = false)

        assertThatThrownBy { status(id) }.isInstanceOf(UpstreamUnavailableException::class.java)
        assertThat(store.state(id)).isEqualTo(InitiationState.APPROVED)
        coVerify(exactly = 1) { rails.submit(any()) }
    }

    @Test
    fun `a refusal long after a lost attempt that created nothing is final`() {
        val id = initiateAndLoseTheAnswer()
        coEvery { rails.submit(any()) } returns RailAnswer.Refused
        store.sentAt = clock.instant().minus(Duration.ofMinutes(11))

        assertThat(status(id)).isEqualTo(PaymentStatus.RJCT)
    }

    @Test
    fun `an old approval that was never sent pays nothing, whether switched on or off`() {
        listOf("true", "false").forEach { switch ->
            decide(PsuDecision.PENDING)
            val id = initiate(requestId = "old-$switch")
            approvedLongAgo(id)

            runBlocking { service(switch).advance(UUID.fromString(id)) }

            assertThat(store.state(id)).describedAs(switch).isEqualTo(InitiationState.REJECTED)
        }
        coVerify(exactly = 0) { rails.submit(any()) }
    }

    @Test
    fun `an old approval whose payment exists reports the real status`() {
        val id = initiateAndLoseTheAnswer()
        approvedLongAgo(id)
        coEvery { rails.find(any()) } returns RAIL_ID

        assertThat(status(id)).isEqualTo(PaymentStatus.ACSC)
        coVerify(exactly = 1) { rails.submit(any()) }
    }

    @Test
    fun `an old approval claims no result while the earlier attempt is unknown, and is never sent again`() {
        val id = initiateAndLoseTheAnswer()
        approvedLongAgo(id)
        assertThat(status(id)).describedAs("the attempt can still arrive").isEqualTo(PaymentStatus.PDNG)

        store.sentAt = clock.instant().minus(Duration.ofMinutes(11))
        coEvery { rails.find(any()) } throws UpstreamUnavailableException("payment rail")
        assertThatThrownBy { status(id) }.isInstanceOf(UpstreamUnavailableException::class.java)
        assertThat(store.state(id)).isEqualTo(InitiationState.APPROVED)

        coEvery { rails.find(any()) } returns null
        assertThat(status(id)).isEqualTo(PaymentStatus.RJCT)
        coVerify(exactly = 1) { rails.submit(any()) }
    }

    @Test
    fun `an approval just inside the limit is still sent, once`() {
        decide(PsuDecision.PENDING)
        val id = initiate()
        approvedLongAgo(id, Duration.ofMinutes(59))

        assertThat(status(id)).isEqualTo(PaymentStatus.ACSC)
        assertThat(status(id)).isEqualTo(PaymentStatus.ACSC)
        coVerify(exactly = 1) { rails.submit(any()) }
    }

    @Test
    fun `while the account's standing is unknown the approval is not spent`() {
        decide(PsuDecision.APPROVED)
        val id = initiate()
        coEvery { accounts.findByIban(DEBTOR) } throws UpstreamUnavailableException("account-service")

        assertThatThrownBy { status(id) }.isInstanceOf(UpstreamUnavailableException::class.java)
        assertThat(store.state(id)).isEqualTo(InitiationState.AWAITING_PSU)
        coVerify(exactly = 0) { approvals.spendPaymentApproval(any(), any()) }
    }

    @Test
    fun `the payer's name and approver come from the bank's records`() {
        decide(PsuDecision.PENDING)
        initiate()

        assertThat(store.rows.values.single().payer)
            .isEqualTo(Payer(ACCOUNT.id, "party-1", "Synthetic Payer"))
    }

    @Test
    fun `a request that cannot be paid as asked is refused before anything is stored`() {
        listOf(
            domestic(amount = "0"),
            domestic(amount = "-1"),
            domestic(amount = "1.001"),
            domestic(amount = "100000000000000"),
            domestic(amount = "1E+30"),
            domestic(currency = "EUR"),
            domestic(creditor = "DE89370400440532013000"),
            domestic(creditor = "CZ0001000000000123456788"),
            domestic(creditor = DEBTOR),
            domestic(date = LocalDate.of(2026, 12, 25)),
            domestic().copy(creditorAgent = "GIBACZPX"),
            domestic().copy(creditorName = " "),
            domestic().copy(creditorName = "x".repeat(71)),
            domestic().copy(remittanceInformationUnstructured = "a\nb"),
        ).forEach { payment ->
            assertThatThrownBy { initiate(payment = payment) }.describedAs("%s", payment)
                .isInstanceOf(Psd2RequestFormatException::class.java)
        }
        assertThat(store.rows).isEmpty()
        coVerify(exactly = 0) { approvals.requestPaymentApproval(any()) }
    }

    @Test
    fun `the largest amount the rails can store is accepted`() {
        decide(PsuDecision.PENDING)
        initiate(payment = domestic(amount = "99999999999999.99"))

        assertThat(store.rows.values.single().instruction.amount).isEqualTo(BigDecimal("99999999999999.99"))
    }

    @Test
    fun `SEPA takes euro only and SIPO has no rail`() {
        decide(PsuDecision.PENDING)
        initiate(product = PaymentProduct.INSTANT_SEPA_CREDIT_TRANSFERS, payment = sepa("EUR"))

        listOf(sepa("CZK"), sepa("EUR").copy(creditorAgent = "COBADEFF")).forEach { payment ->
            assertThatThrownBy { initiate(product = PaymentProduct.SEPA_CREDIT_TRANSFERS, payment = payment) }
                .isInstanceOf(Psd2RequestFormatException::class.java)
        }
        assertThatThrownBy {
            initiate(product = PaymentProduct.SIPO, payment = SipoPayment(account(DEBTOR), "1234567890", "1", null))
        }.isInstanceOf(InvalidPaymentProductException::class.java)
    }

    @Test
    fun `the PSU approves the same frozen payment that is sent`() {
        val sent = mutableListOf<Initiation>()
        coEvery { approvals.requestPaymentApproval(capture(sent)) } returns CHALLENGE
        coEvery { approvals.spendPaymentApproval(any(), capture(sent)) } returns PsuDecision.APPROVED
        coEvery { rails.submit(capture(sent)) } returns RailAnswer.Accepted(RAIL_ID)

        status(initiate())

        assertThat(sent).hasSize(3)
        assertThat(sent.map { it.id to it.instruction.sha256() }.toSet()).hasSize(1)
        assertThat(sent[0].instruction.sha256())
            .isNotEqualTo(sent[0].instruction.copy(creditorIban = DEBTOR).sha256())
    }

    private fun decide(decision: PsuDecision) =
        coEvery { approvals.spendPaymentApproval(CHALLENGE, any()) } returns decision

    private fun initiate(
        payment: Any = domestic(),
        requestId: String = "request-1",
        tpp: String = TPP,
        consent: String? = null,
        product: PaymentProduct = PaymentProduct.DOMESTIC_CZ,
    ): String = runBlocking {
        service.initiatePayment(InitiatePaymentCommand(tpp, consent, product, payment, requestId)).paymentId
    }

    private fun status(id: String): PaymentStatus = runBlocking {
        service.getPaymentStatus(GetPaymentStatusQuery(id, TPP, PaymentProduct.DOMESTIC_CZ))
    }

    private fun initiateAndLoseTheAnswer(): String {
        decide(PsuDecision.APPROVED)
        coEvery { rails.submit(any()) } throws UpstreamUnavailableException("payment rail")
        return initiate().also {
            assertThatThrownBy { status(it) }.isInstanceOf(UpstreamUnavailableException::class.java)
        }
    }

    private fun approvedLongAgo(id: String, age: Duration = Duration.ofMinutes(61)) {
        store.rows.computeIfPresent(UUID.fromString(id)) { _, row ->
            row.copy(state = InitiationState.APPROVED, approvedAt = clock.instant().minus(age))
        }
    }

    private fun authorisation(id: String, authorisationId: String = "$CHALLENGE"): ScaStatusOb = runBlocking {
        service.getAuthorisation(PaymentAuthorisationQuery(id, authorisationId, TPP, PaymentProduct.DOMESTIC_CZ))
    }

    private fun domestic(
        amount: String = "10.5",
        currency: String = "CZK",
        creditor: String = CREDITOR,
        date: LocalDate? = null,
    ) = DomesticCzPayment(
        endToEndIdentification = null,
        debtorAccount = account(DEBTOR),
        instructedAmount = ObAmount(currency, BigDecimal(amount)),
        creditorAccount = account(creditor),
        creditorName = "Synthetic Payee",
        variableSymbol = "123",
        specificSymbol = null,
        constantSymbol = null,
        remittanceInformationUnstructured = null,
        requestedExecutionDate = date,
    )

    private fun sepa(currency: String) = PaymentInitiation(
        endToEndIdentification = "e2e-1",
        debtorAccount = account(DEBTOR),
        instructedAmount = ObAmount(currency, BigDecimal("10.50")),
        creditorAccount = account("DE89370400440532013000"),
        creditorName = "Synthetic Payee",
        creditorAddress = null,
        remittanceInformationUnstructured = null,
        requestedExecutionDate = null,
    )

    private fun account(iban: String) = ObAccountRef(iban, null, null, null, null, null)

    private class MemoryStore(private val clock: Clock) : PaymentInitiationStore {
        val rows = linkedMapOf<UUID, Initiation>()
        var locked = false
        var full = false
        var sentAt: Instant? = null

        fun state(id: String) = rows.getValue(UUID.fromString(id)).state

        override suspend fun findByRequest(tppId: String, product: PaymentProduct, requestId: String) =
            rows.values.find { it.tppId == tppId && it.product == product && it.requestId == requestId }

        override suspend fun addOrGet(initiation: Initiation) =
            findByRequest(initiation.tppId, initiation.product, initiation.requestId)
                ?: initiation.takeUnless { full }?.also { rows[it.id] = it }

        override suspend fun find(id: UUID) = rows[id]

        override suspend fun attachChallenge(id: UUID, challengeId: UUID): UUID {
            rows.computeIfPresent(id) { _, row -> row.copy(challengeId = row.challengeId ?: challengeId) }
            return checkNotNull(rows.getValue(id).challengeId)
        }

        override suspend fun claim(id: UUID) =
            rows[id].takeUnless { locked }?.let { ClaimedInitiation(it.copy(sentAt = sentAt), UUID.randomUUID()) }

        override suspend fun advance(claim: ClaimedInitiation, state: InitiationState, railPaymentId: UUID?) {
            rows.computeIfPresent(claim.initiation.id) { _, row ->
                val approvedAt = if (state == InitiationState.APPROVED) clock.instant() else row.approvedAt
                row.copy(state = state, railPaymentId = railPaymentId, approvedAt = approvedAt)
            }
        }

        override suspend fun sending(claim: ClaimedInitiation) {
            sentAt = clock.instant()
        }

        override suspend fun release(claim: ClaimedInitiation) = Unit

        override suspend fun unfinished(limit: Int) = rows.keys.toList()
    }

    private companion object {
        const val TPP = "PSDCZ-CNB-TPP-1"
        const val DEBTOR = "CZ6508000000192000145399"
        const val CREDITOR = "CZ4501000000000123456788"
        val ACCOUNT =
            LinkedAccount(UUID.randomUUID(), DEBTOR, "party-1", "CZK", "CURRENT", null, open = true, debitable = true)
        val CHALLENGE: UUID = UUID.fromString("d0000000-0000-4000-8000-000000000001")
        val RAIL_ID: UUID = UUID.fromString("e0000000-0000-4000-8000-000000000001")
    }
}

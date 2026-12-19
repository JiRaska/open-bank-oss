// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.integration

import com.openbank.libs.vertx.runOnSafeVertxContext
import com.openbank.pension.application.annuity.AnnuityAdapterCatalog
import com.openbank.pension.application.annuity.AnnuityMarketplaceService
import com.openbank.pension.application.annuity.AnnuityProviderRepository
import com.openbank.pension.application.annuity.AnnuityPurchaseRepository
import com.openbank.pension.application.annuity.AnnuityRails
import com.openbank.pension.application.annuity.AnnuityStores
import com.openbank.pension.application.exit.AnnuityPaymentUnresolvedException
import com.openbank.pension.application.exit.ExitContext
import com.openbank.pension.application.exit.ExitExecutionService
import com.openbank.pension.application.exit.PaymentInstructionRepository
import com.openbank.pension.application.exit.PaymentOrder
import com.openbank.pension.application.exit.PaymentRailRefusedException
import com.openbank.pension.application.exit.PayoutPaymentPort
import com.openbank.pension.application.exit.PayoutRequestRepository
import com.openbank.pension.application.onboarding.TransferRequestRepository
import com.openbank.pension.application.onboarding.TransferService
import com.openbank.pension.application.port.`in`.PensionContractUseCase
import com.openbank.pension.application.port.out.FundAdministrationPort
import com.openbank.pension.application.port.out.PensionContractRepository
import com.openbank.pension.application.port.out.Redemption
import com.openbank.pension.domain.annuity.AnnuityOffer
import com.openbank.pension.domain.annuity.AnnuityProvider
import com.openbank.pension.domain.annuity.AnnuityProviderTerms
import com.openbank.pension.domain.annuity.AnnuityPurchase
import com.openbank.pension.domain.annuity.AnnuityType
import com.openbank.pension.domain.exit.PayoutQuote
import com.openbank.pension.domain.exit.PayoutRequest
import com.openbank.pension.domain.exit.TaxBase
import com.openbank.pension.domain.model.PayoutForm
import com.openbank.pension.domain.transfer.Counterparty
import com.openbank.pension.domain.transfer.TransferDirection
import com.openbank.pension.domain.transfer.TransferOrigin
import com.openbank.pension.domain.transfer.TransferRequest
import com.openbank.pension.infrastructure.annuity.ReferenceRestAnnuityAdapter
import com.openbank.pension.infrastructure.exit.temporal.ExitActivitiesImpl
import com.openbank.pension.infrastructure.onboarding.temporal.PensionActivitiesImpl
import com.openbank.pension.it.PostgresTestResource
import com.openbank.pension.testsupport.ContractFixtures
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import io.vertx.core.Vertx
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.future.await
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * #18759: an activity whose dependency answers on a foreign thread must still commit the write that
 * follows. Each flow runs once, from a plain thread as Temporal does it, against real Postgres:
 * through the production activity bean, and (the negative control) through the
 * `Dispatchers.Unconfined` bridge it replaced, which must fail at that write and leave the row as it was.
 *
 * Activities are called directly, never through a workflow, so no retry can hide a failed attempt.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
@TestProfile(PensionActivityContextIT.OwnApp::class)
class PensionActivityContextIT {

    class OwnApp : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.pension.onboarding.task-queue" to "it-context-pension-onboarding",
            "openbank.pension.exit.task-queue" to "it-context-pension-exit",
            "openbank.pension.annuity.partners.context-safe.token" to "it-token",
            "openbank.pension.annuity.partners.context-unconfined.token" to "it-token",
            "openbank.pension.annuity.partners.paid-unrecorded.token" to "it-token",
            "openbank.pension.annuity.partners.paid-disabled.token" to "it-token",
            "openbank.pension.annuity.partners.premium-refused.token" to "it-token",
        )
    }

    @Inject
    lateinit var contractUseCase: PensionContractUseCase

    @Inject
    lateinit var contracts: PensionContractRepository

    @Inject
    lateinit var payouts: PayoutRequestRepository

    @Inject
    lateinit var purchases: AnnuityPurchaseRepository

    @Inject
    lateinit var providers: AnnuityProviderRepository

    @Inject
    lateinit var transfers: TransferRequestRepository

    @Inject
    lateinit var transferServices: Instance<TransferService>

    @Inject
    lateinit var fund: FundAdministrationPort

    @Inject
    lateinit var clock: Clock

    @Inject
    lateinit var exitExecution: ExitExecutionService

    @Inject
    lateinit var exitActivities: ExitActivitiesImpl

    @Inject
    lateinit var exitContext: ExitContext

    @Inject
    lateinit var instructions: PaymentInstructionRepository

    @Inject
    lateinit var annuityAdapters: AnnuityAdapterCatalog

    @ConfigProperty(name = "quarkus.datasource.jdbc.url")
    lateinit var jdbcUrl: String

    @ConfigProperty(name = "quarkus.datasource.username")
    lateinit var dbUser: String

    @ConfigProperty(name = "quarkus.datasource.password")
    lateinit var dbPassword: String

    private lateinit var partner: PartnerStub

    @BeforeEach
    fun startPartner() {
        partner = PartnerStub()
    }

    @AfterEach
    fun stopPartner() = partner.stop()

    // ---- annuity: the real JDK sendAsync of ReferenceRestAnnuityAdapter, then the purchase write ----

    @Test
    fun `an annuity bought over the partner's HTTP protocol is recorded in one attempt`() {
        val payout = annuityPayout("context-safe")

        onWorkerThread { exitActivities.payoutSingle(payout.toString()) }

        assertThat(partner.applicationKeys).containsExactly(applyKey(payout))
        assertThat(purchaseRow(payout)).startsWith("ACTIVE|")
        assertThat(
            query(
                "SELECT status || '|' || (body::jsonb #>> '{annuity,policyRef}') " +
                    "FROM pension_payout_requests WHERE aggregate_id = ?",
                payout,
            ),
        ).isEqualTo("IN_PAYMENT|$POLICY_REF")
        assertThat(premiumRow(payout)).isEqualTo("SENT")
    }

    /** The negative control, and the retry after it: the partner sees the same key both times. */
    @Test
    fun `the Unconfined bridge loses the accepted annuity application and the next attempt repeats its key`() {
        val payout = annuityPayout("context-unconfined")
        val purchaseBefore = purchaseRow(payout)
        val payoutBefore = payoutRow(payout)
        assertThat(purchaseBefore).startsWith("SELECTED|")

        assertThatThrownBy { onWorkerThread { unconfinedBridge { exitExecution.payoutSingle(payout) } } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining(NO_CONTEXT)

        assertThat(partner.applicationKeys).describedAs("it failed at the write, after the partner accepted")
            .containsExactly(applyKey(payout))
        assertThat(purchaseRow(payout)).isEqualTo(purchaseBefore)
        assertThat(payoutRow(payout)).isEqualTo(payoutBefore)
        assertThat(premiumRow(payout)).isNull()

        onWorkerThread { exitActivities.payoutSingle(payout.toString()) }

        assertThat(partner.applicationKeys).containsExactly(applyKey(payout), applyKey(payout))
        assertThat(purchaseRow(payout)).startsWith("ACTIVE|")
    }

    // ---- annuity: the premium left, but the write that records it failed (#19354) ----

    @Test
    fun `a premium that was paid but not recorded completes on the retry with one payment`() {
        val payout = annuityPayout("paid-unrecorded")
        val rail = PremiumRail()
        val activities = annuityActivities(rail, failingWrites = 1)

        assertPaidButNotRecorded(payout, rail, activities)
        onWorkerThread { activities.payoutSingle(payout.toString()) }

        assertIssuedWithOnePayment(payout, rail)
    }

    /** The partner gate must not decide a retry: the payment left while the partner was still active. */
    @Test
    fun `a partner disabled after the premium was paid is neither cancelled nor compensated on the retry`() {
        val payout = annuityPayout("paid-disabled")
        val rail = PremiumRail()
        val activities = annuityActivities(rail, failingWrites = 1)

        assertPaidButNotRecorded(payout, rail, activities)
        runOnSafeVertxContext {
            providers.save(requireNotNull(providers.find("paid-disabled")).disable(clock.instant()))
        }
        onWorkerThread { activities.payoutSingle(payout.toString()) }

        assertIssuedWithOnePayment(payout, rail)
    }

    @Test
    fun `a premium the rail refuses cancels the application and is compensated once`() {
        val payout = annuityPayout("premium-refused")
        val rail = PremiumRail(refuses = true)
        val activities = annuityActivities(rail)

        repeat(2) { onWorkerThread { activities.payoutSingle(payout.toString()) } }

        assertThat(rail.payments).isEmpty()
        assertThat(partner.cancellationKeys).containsExactly("pension-annuity-$payout-cancel-unpaid")
        assertThat(rail.compensations).containsExactly("pension-annuity-$payout-resubscribe")
        assertThat(purchaseRow(payout)).startsWith("FAILED|")
        assertThat(payoutRow(payout)).startsWith("REVERSED|")
    }

    private fun assertPaidButNotRecorded(payout: UUID, rail: PremiumRail, activities: ExitActivitiesImpl) {
        assertThatThrownBy { onWorkerThread { activities.payoutSingle(payout.toString()) } }
            .isExactlyInstanceOf(AnnuityPaymentUnresolvedException::class.java)
        assertThat(rail.payments.keys).describedAs("the money left").containsExactly(premiumKey(payout))
        assertThat(premiumRow(payout)).isEqualTo("PENDING")
        assertThat(purchaseRow(payout)).startsWith("APPLIED|")
    }

    private fun assertIssuedWithOnePayment(payout: UUID, rail: PremiumRail) {
        assertThat(rail.calls).describedAs("the retry asks the rail again").hasSize(2)
        assertThat(rail.calls.distinct()).describedAs("with the same instruction").hasSize(1)
        assertThat(rail.payments.keys).containsExactly(premiumKey(payout))
        assertThat(partner.cancellationKeys).isEmpty()
        assertThat(rail.compensations).isEmpty()
        assertThat(premiumRow(payout)).isEqualTo("SENT")
        assertThat(purchaseRow(payout)).startsWith("ACTIVE|")
    }

    /** One payment per idempotency key, as domestic-payment keeps it; also counts the re-subscriptions. */
    private class PremiumRail(private val refuses: Boolean = false) : PayoutPaymentPort {
        val calls = CopyOnWriteArrayList<PaymentOrder>()
        val payments = ConcurrentHashMap<String, String>()
        val compensations = CopyOnWriteArrayList<String>()

        override suspend fun pay(order: PaymentOrder): String {
            if (refuses) throw PaymentRailRefusedException("the rail cannot address this account")
            calls += order
            return payments.computeIfAbsent(order.idempotencyKey) { "PAY-${UUID.randomUUID()}" }
        }
    }

    /** The production activity bean's code over the real repositories; only the outbound rails are replaced. */
    private fun annuityActivities(rail: PremiumRail, failingWrites: Int = 0): ExitActivitiesImpl {
        val remaining = AtomicInteger(failingWrites)
        val recording = object : PaymentInstructionRepository by instructions {
            override suspend fun markSent(idempotencyKey: String, paymentRef: String) {
                check(remaining.getAndDecrement() <= 0) { "the payment reference could not be written" }
                instructions.markSent(idempotencyKey, paymentRef)
            }
        }
        val countingFund = object : FundAdministrationPort by fund {
            override suspend fun subscribe(
                contractId: UUID,
                amount: BigDecimal,
                currency: String,
                idempotencyKey: String,
            ): String {
                rail.compensations += idempotencyKey
                return fund.subscribe(contractId, amount, currency, idempotencyKey)
            }
        }
        val marketplace = AnnuityMarketplaceService(
            contractUseCase,
            AnnuityStores(purchases, providers, payouts, recording),
            AnnuityRails(annuityAdapters, exitContext.gateways.sca, rail, countingFund),
            exitContext.packs,
            clock,
            Duration.ofSeconds(5),
        )
        val gateways = exitContext.gateways.copy(annuities = marketplace)
        return ExitActivitiesImpl(ExitExecutionService(exitContext.copy(gateways = gateways)))
    }

    // ---- transfer-out: a redemption that completes on a foreign thread, then the transfer write ----

    @Test
    fun `a redemption that answers on a foreign thread is recorded in one attempt`() {
        val transfer = valuatedTransferOut()
        val redemptions = CopyOnWriteArrayList<String>()

        val reference = onWorkerThread { activitiesOver(transferService(redemptions)).redeem(transfer) }

        assertThat(redemptions).containsExactly("transfer-out:$transfer")
        assertThat(reference).isEqualTo("transfer-out:$transfer")
        assertThat(
            query(
                "SELECT status || '|' || (payload::jsonb ->> 'redemptionRef') " +
                    "FROM pension_transfer_requests WHERE transfer_id = ?",
                transfer,
            ),
        ).isEqualTo("VALUATED|$reference")
    }

    @Test
    fun `the Unconfined bridge loses the reference of the same redemption`() {
        val transfer = valuatedTransferOut()
        val before = transferRow(transfer)
        val redemptions = CopyOnWriteArrayList<String>()
        val service = transferService(redemptions)

        assertThatThrownBy { onWorkerThread { unconfinedBridge { service.redeemOut(transfer) } } }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining(NO_CONTEXT)

        assertThat(redemptions).describedAs("it failed at the write, after the units were ordered sold")
            .containsExactly("transfer-out:$transfer")
        assertThat(transferRow(transfer)).isEqualTo(before)
    }

    // ---- fixtures, written through the real repositories ----

    /** A redeemed ANNUITY payout whose participant selected an offer of [partnerId]; returns its id. */
    private fun annuityPayout(partnerId: String): UUID = runOnSafeVertxContext {
        val now = clock.instant()
        val party = UUID.randomUUID()
        val contract = ContractFixtures.activeContract(
            contractUseCase,
            contracts,
            party,
            birthDate = LocalDate.parse("1960-02-02"),
            startDate = LocalDate.parse("2010-01-01"),
        )
        val zero = BigDecimal("0.00")
        val quote = PayoutQuote(PayoutForm.ANNUITY, PREMIUM, PREMIUM, TaxBase.NONE, zero, zero, PREMIUM, "CZK", 1)
        val payout = payouts.save(
            PayoutRequest.quote(contract, party, quote, 30, now)
                .confirm(IBAN, "sca-confirm", UUID.randomUUID().toString(), LocalDate.now(clock), now)
                .markRedeemed(PREMIUM, now),
        )
        providers.save(
            AnnuityProvider.draft(partnerId, partnerTerms(), "maker", now)
                .requestActivation("maker", now)
                .approveActivation("checker", now),
        )
        val offer = AnnuityOffer(
            offerId = "OFFER-1", partnerId = partnerId, partnerName = "Example Life", type = AnnuityType.LIFELONG,
            premium = PREMIUM, currency = "CZK", monthlyAmount = MONTHLY,
            validUntil = now.plus(Duration.ofDays(3)), illustrative = true, providerVersion = 1,
        )
        purchases.save(
            AnnuityPurchase.offered(payout.id, contract, party, PREMIUM, "CZK", listOf(offer), emptyList(), now)
                .select(partnerId, offer.offerId, "sca-select", now),
        )
        payout.id
    }

    private fun partnerTerms() = AnnuityProviderTerms(
        legalName = "Example Life", legalEntityPartyId = UUID.randomUUID(), licenceRef = "L-1",
        licenceAuthority = "EXAMPLE", jurisdictions = setOf("CZ"), supportedTypes = setOf(AnnuityType.LIFELONG),
        currency = "CZK", minPremium = BigDecimal("1000"), maxPremium = BigDecimal("10000000"), coolingOffDays = 30,
        premiumIban = IBAN, adapter = ReferenceRestAnnuityAdapter.KIND, endpointUrl = partner.baseUrl,
        effectiveFrom = LocalDate.parse("2020-01-01"),
    )

    private fun valuatedTransferOut(): UUID = runOnSafeVertxContext {
        val now = Instant.now()
        val party = UUID.randomUUID()
        val contract = ContractFixtures.activeContract(contractUseCase, contracts, party)
        transfers.save(
            TransferRequest.request(
                direction = TransferDirection.OUT,
                origin = TransferOrigin.PARTICIPANT,
                contractId = contract,
                partyId = party,
                counterparty = Counterparty("P2", "Receiving", "C-${UUID.randomUUID()}"),
                currency = "CZK",
                signatureRef = "sca-seed",
                deadline = LocalDate.now().plusDays(30),
                now = now,
            ).valuated(BigDecimal("1000.00"), BigDecimal("0.00"), now),
        ).id
    }

    /**
     * The real service over the real transfer repository. The fund register answers from a plain
     * thread; every collaborator the redemption must not touch is a strict mock that fails if called.
     */
    private fun transferService(redemptions: MutableList<String>) = TransferService(
        transfers = transfers,
        applications = mockk(),
        contracts = contracts,
        packs = mockk(),
        counterparties = mockk(),
        funds = object : FundAdministrationPort by fund {
            override suspend fun redeem(
                contractId: UUID,
                amount: BigDecimal,
                currency: String,
                idempotencyKey: String,
            ): Redemption {
                redemptions += idempotencyKey
                return answeredOnForeignThread(Redemption(idempotencyKey, amount))
            }
        },
        signatures = mockk(),
        orchestrator = mockk(),
        onboarding = mockk(),
        transferInBooking = mockk(),
        tx = mockk(),
        clock = clock,
        notifier = mockk(),
    )

    private fun activitiesOver(service: TransferService): PensionActivitiesImpl {
        // Delegation, not a mock: MockK cannot load the return type through the Quarkus class loader.
        val instance = object : Instance<TransferService> by transferServices {
            override fun get(): TransferService = service
        }
        return PensionActivitiesImpl(mockk(), instance)
    }

    private suspend fun <T> answeredOnForeignThread(value: T): T {
        val answer = CompletableFuture<T>()
        Thread({
            Thread.sleep(ANSWER_DELAY_MS)
            answer.complete(value)
        }, "foreign-answer").start()
        return answer.await()
    }

    // ---- bridges and threads ----

    /** The bridge both activity classes used before #18759, verbatim. */
    private fun <T> unconfinedBridge(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni() }

    /** Runs [block] as a Temporal activity thread does: a plain thread with no Vert.x context. */
    private fun <T> onWorkerThread(block: () -> T): T {
        val result = CompletableFuture<T>()
        Thread({
            runCatching {
                check(Vertx.currentContext() == null) { "the worker thread must not carry a Vert.x context" }
                block()
            }.fold(result::complete, result::completeExceptionally)
        }, "temporal-activity-like-worker").start()
        return try {
            result.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        }
    }

    // ---- committed rows, read over plain JDBC ----

    private fun purchaseRow(id: UUID) = exitRow("pension_annuity_purchases", id)

    private fun payoutRow(id: UUID) = exitRow("pension_payout_requests", id)

    private fun exitRow(table: String, id: UUID) =
        query("SELECT status || '|' || row_version || '|' || body FROM $table WHERE aggregate_id = ?", id)

    private fun transferRow(id: UUID) = query(
        "SELECT status || '|' || version || '|' || payload FROM pension_transfer_requests WHERE transfer_id = ?",
        id,
    )

    private fun premiumRow(payout: UUID) = query(
        "SELECT status FROM pension_payment_instructions WHERE idempotency_key = ?",
        premiumKey(payout),
    )

    private fun query(sql: String, key: Any): String? =
        DriverManager.getConnection(jdbcUrl, dbUser, dbPassword).use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.setObject(1, key)
                statement.executeQuery().use(::firstValue)
            }
        }

    private fun firstValue(rows: ResultSet): String? = if (rows.next()) rows.getString(1) else null

    private fun premiumKey(payout: UUID) = "pension-annuity-$payout-premium"

    private fun applyKey(payout: UUID) = "pension-annuity-$payout-apply"

    /** The reference-protocol routes a purchase uses. It answers late, so the caller really suspends. */
    private class PartnerStub {
        val applicationKeys = CopyOnWriteArrayList<String>()
        val cancellationKeys = CopyOnWriteArrayList<String>()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/annuity/v1/policies") { exchange -> exchange.use(::answer) }
            start()
        }
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        fun stop() = server.stop(0)

        private fun answer(exchange: HttpExchange) {
            exchange.requestBody.readAllBytes()
            val body = if (exchange.requestURI.path.endsWith("/cancellation")) {
                cancellationKeys += exchange.requestHeaders.getFirst("Idempotency-Key")
                """{"applicationRef":"APP-1","state":"CANCELLED"}"""
            } else if (exchange.requestMethod == "POST") {
                applicationKeys += exchange.requestHeaders.getFirst("Idempotency-Key")
                """{"applicationRef":"APP-1","state":"APPLIED"}"""
            } else {
                """{"applicationRef":"APP-1","state":"ACTIVE","policyRef":"$POLICY_REF","monthlyAmount":4000.00}"""
            }
            Thread.sleep(ANSWER_DELAY_MS)
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    private companion object {
        const val IBAN = "CZ6508000000192000145399"
        const val POLICY_REF = "POL-1"
        const val NO_CONTEXT = "No current Vertx context"
        const val ANSWER_DELAY_MS = 200L
        const val WAIT_SECONDS = 30L
        val PREMIUM = BigDecimal("1000000.00")
        val MONTHLY = BigDecimal("4000.00")
    }
}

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
import com.openbank.pension.application.exit.ExitConcurrentUpdateException
import com.openbank.pension.application.exit.ExitContext
import com.openbank.pension.application.exit.ExitExecutionService
import com.openbank.pension.application.exit.ExitWorkflowLauncher
import com.openbank.pension.application.exit.InstructionStatus
import com.openbank.pension.application.exit.PaymentInstruction
import com.openbank.pension.application.exit.PaymentInstructionRepository
import com.openbank.pension.application.exit.PaymentOrder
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
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.asUni
import io.temporal.client.WorkflowClient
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
import org.hamcrest.CoreMatchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.sql.Connection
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
 * Activities are called directly, so no retry can hide a failed attempt; the one test that is about the
 * retry starts the production workflow.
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
            "openbank.pension.annuity.partners.overlap-pay.token" to "it-token",
            "openbank.pension.annuity.partners.overlap-refuse.token" to "it-token",
            "openbank.pension.annuity.partners.claim-race.token" to "it-token",
            "openbank.pension.annuity.partners.cancel-retried.token" to "it-token",
            "openbank.pension.annuity.partners.refund-conflict.token" to "it-token",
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

    @Inject
    lateinit var launcher: ExitWorkflowLauncher

    @Inject
    lateinit var workflows: WorkflowClient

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
        disable("paid-disabled")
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
        assertThat(premiumRow(payout)).isEqualTo("REFUSED")
        assertThat(purchaseRow(payout)).startsWith("FAILED|")
        assertThat(payoutRow(payout)).startsWith("REVERSED|")
    }

    // ---- two attempts at once: the instruction row decides whether the premium is paid or refused ----

    @Test
    fun `overlapping attempts, the payment claims first - it is paid once and never compensated`() {
        val rail = PremiumRail()

        val payout = overlappingAttempts("overlap-pay", rail, first = InstructionStatus.PENDING)

        assertThat(rail.payments.keys).containsExactly(premiumKey(payout))
        assertThat(partner.cancellationKeys).isEmpty()
        assertThat(rail.compensations).isEmpty()
        assertThat(premiumRow(payout)).isEqualTo("SENT")
        assertThat(purchaseRow(payout)).startsWith("ACTIVE|")
    }

    @Test
    fun `overlapping attempts, the refusal claims first - it is compensated once and never paid`() {
        val rail = PremiumRail()

        val payout = overlappingAttempts("overlap-refuse", rail, first = InstructionStatus.REFUSED)

        assertCompensatedAndNeverPaid(payout, rail)
    }

    /** Both transactions find no row: Postgres makes the second insert wait, and then refuses it. */
    @Test
    fun `a claim that loses the insert race fails in a way the workflow retries, and then follows the winner`() {
        val payout = annuityPayout("claim-race")
        val rail = PremiumRail()
        val gate = ClaimGate()
        val activities = annuityActivities(rail, beforeClaim = gate::hold)
        val paying = startOnWorkerThread { activities.payoutSingle(payout.toString()) }
        gate.awaitArrival(InstructionStatus.PENDING)

        connect().use { winner ->
            winner.autoCommit = false
            winner.insertRefusal(payout)
            gate.release(InstructionStatus.PENDING)
            awaitBlockedBy(winner)
            winner.commit()
        }

        assertThatThrownBy { resultOf(paying) }
            .isNotInstanceOfAny(IllegalStateException::class.java, IllegalArgumentException::class.java)
            .describedAs("lost on the instruction key, not on another constraint")
            .hasStackTraceContaining("pension_payment_instructions_idempotency_key_key")
        onWorkerThread { activities.payoutSingle(payout.toString()) }
        assertCompensatedAndNeverPaid(payout, rail)
    }

    /**
     * The paying attempt passes the partner gate and stops before it claims the instruction; the partner is
     * disabled; a second attempt decides to refuse and stops at the same place. [first] then claims first.
     * The attempt that claims second must follow that decision, and loses its write to the first.
     */
    private fun overlappingAttempts(partnerId: String, rail: PremiumRail, first: InstructionStatus): UUID {
        val payout = annuityPayout(partnerId)
        val gate = ClaimGate()
        val activities = annuityActivities(rail, beforeClaim = gate::hold)
        val attempt = { startOnWorkerThread { activities.payoutSingle(payout.toString()) } }

        val paying = attempt()
        gate.awaitArrival(InstructionStatus.PENDING)
        disable(partnerId)
        val refusing = attempt()
        gate.awaitArrival(InstructionStatus.REFUSED)
        assertThat(premiumRow(payout)).describedAs("both decided, neither has claimed").isNull()

        val paysFirst = first == InstructionStatus.PENDING
        gate.release(first)
        resultOf(if (paysFirst) paying else refusing)
        gate.release(if (paysFirst) InstructionStatus.REFUSED else InstructionStatus.PENDING)
        assertThatThrownBy { resultOf(if (paysFirst) refusing else paying) }
            .isInstanceOf(ExitConcurrentUpdateException::class.java)

        onWorkerThread { activities.payoutSingle(payout.toString()) }
        return payout
    }

    private fun assertCompensatedAndNeverPaid(payout: UUID, rail: PremiumRail) {
        assertThat(rail.calls).isEmpty()
        assertThat(partner.cancellationKeys.distinct()).containsExactly("pension-annuity-$payout-cancel-unpaid")
        assertThat(rail.compensations).containsExactly("pension-annuity-$payout-resubscribe")
        assertThat(premiumRow(payout)).isEqualTo("REFUSED")
        assertThat(purchaseRow(payout)).startsWith("FAILED|")
        assertThat(payoutRow(payout)).startsWith("REVERSED|")
    }

    /** Holds every claim until the test releases its status, so the order of the claims is chosen, not timed. */
    private class ClaimGate {
        private val arrived = ConcurrentHashMap<InstructionStatus, CompletableFuture<Unit>>()
        private val released = ConcurrentHashMap<InstructionStatus, CompletableFuture<Unit>>()

        suspend fun hold(instruction: PaymentInstruction) {
            signal(arrived, instruction.status).complete(Unit)
            signal(released, instruction.status).await()
        }

        fun awaitArrival(status: InstructionStatus) {
            signal(arrived, status).get(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        fun release(status: InstructionStatus) {
            signal(released, status).complete(Unit)
        }

        private fun signal(
            signals: ConcurrentHashMap<InstructionStatus, CompletableFuture<Unit>>,
            status: InstructionStatus,
        ) = signals.computeIfAbsent(status) { CompletableFuture() }
    }

    /** An id far above those Hibernate allocates, so that only the instruction key can collide. */
    private fun Connection.insertRefusal(payout: UUID) = prepareStatement(
        "INSERT INTO pension_payment_instructions (id, idempotency_key, contract_id, purpose, amount, " +
            "currency, creditor_iban, status, refusal_reason, created_at, updated_at) " +
            "SELECT 1000000000000 + (random() * 1000000000)::bigint, ?, contract_id, 'ANNUITY_PREMIUM', " +
            "1000000, 'CZK', '$IBAN', 'REFUSED', 'another attempt', now(), now() " +
            "FROM pension_payout_requests WHERE aggregate_id = ?",
    ).use { statement ->
        statement.setString(1, premiumKey(payout))
        statement.setObject(2, payout)
        assertThat(statement.executeUpdate()).isEqualTo(1)
    }

    /** Returns once Postgres reports a session waiting for a lock that [holder] has. */
    private fun awaitBlockedBy(holder: Connection) {
        val pid = holder.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_backend_pid()").use { requireNotNull(firstValue(it)).toInt() }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (query("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))", pid) == "0") {
            check(System.nanoTime() < deadline) { "no session waits for the uncommitted claim" }
        }
    }

    // ---- after the refusal: the partner is unavailable, and a refund that cannot be recorded ----

    @Test
    fun `a partner that fails to cancel is asked again by the production workflow`() {
        val payout = annuityPayout("cancel-retried")
        runOnSafeVertxContext { purchases.save(applied(payout, "cancel-retried")) }
        disable("cancel-retried")
        partner.failingCancellations.set(1)

        launcher.startPayout(payout)
        workflows.newUntypedWorkflowStub("pension-payout-$payout")
            .getResult(WAIT_SECONDS, TimeUnit.SECONDS, Void::class.java)

        assertThat(partner.cancellationKeys).hasSize(2).containsOnly("pension-annuity-$payout-cancel-unpaid")
        assertThat(premiumRow(payout)).isEqualTo("REFUSED")
        assertThat(purchaseRow(payout)).startsWith("FAILED|")
        assertThat(payoutRow(payout)).startsWith("REVERSED|")
    }

    @Test
    @TestSecurity(user = "alice", roles = ["ROLE_OPERATOR"])
    fun `an operator sync whose refund is not recorded answers 409`() {
        val payout = annuityPayout("refund-conflict")
        partner.refundRef = "REFUND-1"
        runOnSafeVertxContext {
            val cancelled = applied(payout, "refund-conflict")
                .markPremiumSent("PAY-1", clock.instant())
                .markActive(POLICY_REF, MONTHLY, LocalDate.now(clock), 30, clock.instant())
                .cancelInCoolingOff(LocalDate.now(clock), clock.instant())
            purchases.save(cancelled)
            // The same key under another amount: the refund is refused as a conflict, not paid.
            instructions.recordIfAbsent(
                PaymentInstruction(
                    "pension-annuity-$payout-refund-cooling-off",
                    cancelled.contractId,
                    "ANNUITY_COOLING_OFF_REFUND",
                    BigDecimal.ONE,
                    "CZK",
                    IBAN,
                    InstructionStatus.PENDING,
                ),
            )
        }

        given().header("Idempotency-Key", UUID.randomUUID().toString())
            .post("/api/v2/pension/operator/annuity-purchases/$payout/sync")
            .then().statusCode(409)
            .body("detail", containsString("is not recorded"))
            .body("error", containsString("is not recorded"))
        assertThat(purchaseRow(payout)).startsWith("CANCELLED|")
    }

    /** The selected purchase after the partner accepted the application; not saved. */
    private suspend fun applied(payout: UUID, partnerId: String): AnnuityPurchase {
        val live = requireNotNull(requireNotNull(providers.find(partnerId)).live(LocalDate.now(clock)))
        return requireNotNull(purchases.findById(payout)).markApplied("APP-1", live, clock.instant())
    }

    private fun disable(partnerId: String) = runOnSafeVertxContext {
        providers.save(requireNotNull(providers.find(partnerId)).disable(clock.instant()))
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
        // The database returns the amount with another scale, so only its value is compared.
        assertThat(rail.calls.map { it.copy(amount = it.amount.stripTrailingZeros()) }.distinct())
            .describedAs("with the same instruction").hasSize(1)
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
            calls += order
            return payments.computeIfAbsent(order.idempotencyKey) { "PAY-${UUID.randomUUID()}" }
        }

        override fun refusal(order: PaymentOrder): String? = "the rail cannot address this account".takeIf { refuses }
    }

    /** The production activity bean's code over the real repositories; only the outbound rails are replaced. */
    private fun annuityActivities(
        rail: PremiumRail,
        failingWrites: Int = 0,
        beforeClaim: suspend (PaymentInstruction) -> Unit = {},
    ): ExitActivitiesImpl {
        val remaining = AtomicInteger(failingWrites)
        val recording = object : PaymentInstructionRepository by instructions {
            override suspend fun recordIfAbsent(instruction: PaymentInstruction): PaymentInstruction {
                beforeClaim(instruction)
                return instructions.recordIfAbsent(instruction)
            }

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
    private fun <T> onWorkerThread(block: () -> T): T = resultOf(startOnWorkerThread(block))

    private fun <T> startOnWorkerThread(block: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        Thread({
            runCatching {
                check(Vertx.currentContext() == null) { "the worker thread must not carry a Vert.x context" }
                block()
            }.fold(result::complete, result::completeExceptionally)
        }, "temporal-activity-like-worker").start()
        return result
    }

    private fun <T> resultOf(attempt: CompletableFuture<T>): T = try {
        attempt.get(WAIT_SECONDS, TimeUnit.SECONDS)
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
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

    private fun connect(): Connection = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword)

    private fun query(sql: String, key: Any): String? = connect().use { connection ->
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

        /** Cancellations still to be answered with 503. */
        val failingCancellations = AtomicInteger()

        /** Once set, the policy reads as cancelled with the premium returned under this reference. */
        @Volatile
        var refundRef: String? = null
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/annuity/v1/policies") { exchange -> exchange.use(::answer) }
            start()
        }
        val baseUrl = "http://127.0.0.1:${server.address.port}"

        fun stop() = server.stop(0)

        private fun answer(exchange: HttpExchange) {
            exchange.requestBody.readAllBytes()
            var status = 200
            val body = if (exchange.requestURI.path.endsWith("/cancellation")) {
                cancellationKeys += exchange.requestHeaders.getFirst("Idempotency-Key")
                if (failingCancellations.getAndDecrement() > 0) status = 503
                """{"applicationRef":"APP-1","state":"CANCELLED"}"""
            } else if (exchange.requestMethod == "POST") {
                applicationKeys += exchange.requestHeaders.getFirst("Idempotency-Key")
                """{"applicationRef":"APP-1","state":"APPLIED"}"""
            } else if (refundRef != null) {
                """{"applicationRef":"APP-1","state":"CANCELLED","refundRef":"$refundRef"}"""
            } else {
                """{"applicationRef":"APP-1","state":"ACTIVE","policyRef":"$POLICY_REF","monthlyAmount":4000.00}"""
            }
            Thread.sleep(ANSWER_DELAY_MS)
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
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

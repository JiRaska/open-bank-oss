// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.integration

import com.openbank.libs.governance.StaffIdentity
import com.openbank.swift.application.port.`in`.SendSwiftCommand
import com.openbank.swift.application.port.`in`.SwiftUseCase
import com.openbank.swift.application.port.out.DebtorStanding
import com.openbank.swift.application.port.out.SwiftRepository
import com.openbank.swift.application.usecase.CUSTOMER_NOTICE_EVENT_TYPE
import com.openbank.swift.application.usecase.DecideDispatchResolution
import com.openbank.swift.application.usecase.ProposeDispatchResolution
import com.openbank.swift.application.usecase.SwiftDispatchResolutionService
import com.openbank.swift.application.usecase.SwiftSchemeDispatch
import com.openbank.swift.domain.model.SchemeAnswer
import com.openbank.swift.domain.model.SwiftMessage
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftStatus
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * #15724 over PostgreSQL and the REAL retry scheduler: a rejected customer payment has exactly one
 * notice request, committed with the rejection, and a payment that was or may have been sent has none.
 * The outbox dispatcher is off in this profile, so nothing here depends on Kafka.
 */
@QuarkusTest
@TestProfile(SwiftCustomerNoticeIT.Profile::class)
@QuarkusTestResource(SwiftOperatorTransitionOutboxIT.InMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.swift.it.PostgresRedisTestResource::class)
@TestSecurity(user = "notice-test", roles = ["ROLE_PAYMENTS"])
class SwiftCustomerNoticeIT {
    class Profile : SwiftDebtorStandingRetryIT.Profile() {
        override fun getConfigOverrides(): Map<String, String> =
            super.getConfigOverrides() + ("openbank.swift.customer-notice.enabled" to "true")
    }

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var useCase: SwiftUseCase

    @Inject
    lateinit var repository: SwiftRepository

    @Inject
    lateinit var dispatch: SwiftSchemeDispatch

    @Inject
    lateinit var resolutions: SwiftDispatchResolutionService

    @AfterEach
    fun reset() = StubAccountStandingPort.answers.clear()

    @Test
    fun `a refused payment has one notice in the transaction of the rejection, also after a replay`() {
        val command = customerPayment(accountAnswering { DebtorStanding.REFUSED })
        val rejected = send(command)
        assertThat(rejected.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(send(command).id).isEqualTo(rejected.id)

        assertThat(notices(rejected.id)).isEqualTo(1)
        assertThat(
            count(
                "select count(*) from swift_messages m join swift_outbox o on o.aggregate_id = m.id " +
                    "where m.id = ? and m.xmin = o.xmin",
                rejected.id,
            ),
        ).describedAs("rejection, status event and notice commit together").isEqualTo(2)
        assertThat(
            count("$NOTICE and payload::jsonb->>'partyId' = '${command.customerPartyId}'", rejected.id),
        ).isEqualTo(1)
    }

    @Test
    fun `a payment rejected by the retry sweep has one notice`() {
        val id = send(customerPayment(accountAnswering { DebtorStanding.UNAVAILABLE })).id
        assertThat(notices(id)).isZero()
        await(id, "REJECTED")
        Thread.sleep(SETTLE_MS)
        assertThat(notices(id)).isEqualTo(1)
    }

    @Test
    fun `a payment sent after a retry has no notice`() {
        val asked = AtomicInteger()
        val account = accountAnswering {
            if (asked.incrementAndGet() == 1) DebtorStanding.UNAVAILABLE else DebtorStanding.ALLOWED
        }
        val id = send(customerPayment(account)).id
        await(id, "COMPLETED")
        assertThat(notices(id)).isZero()
    }

    @Test
    fun `a payment that may already have been sent is not announced as rejected`() {
        val account = accountAnswering { DebtorStanding.UNAVAILABLE }
        val stale = send(customerPayment(account))
        assertThat(onContext { repository.claimSchemeDispatch(stale.id, Instant.now()) }).isTrue()
        StubAccountStandingPort.answers[account] = { DebtorStanding.REFUSED }

        assertThat(onContext { dispatch.dispatch(stale) }.status).isEqualTo(SwiftStatus.VALIDATED)
        assertThat(notices(stale.id)).isZero()
    }

    @Test
    fun `a payment the scheme refused, as two people recorded, has one notice`() {
        val id = send(customerPayment(accountAnswering { DebtorStanding.UNAVAILABLE })).id
        val claimedAt = Instant.now().minusSeconds(CLAIM_AGE_SECONDS).truncatedTo(ChronoUnit.MICROS)
        assertThat(onContext { repository.claimSchemeDispatch(id, claimedAt) }).isTrue()
        val proposal = ProposeDispatchResolution(id, SchemeAnswer.REFUSED, "report 7", ANNA, "notice-$id")
        val resolution = onContext { resolutions.propose(proposal) }
        assertThat(notices(id)).isZero()

        val decision = DecideDispatchResolution(id, resolution.id, true, "checked", false, BEN)
        repeat(2) { onContext { resolutions.decide(decision) } }
        assertThat(notices(id)).isEqualTo(1)
        assertThat(count("select count(*) from swift_outbox where aggregate_id = ?", id)).isEqualTo(2)
    }

    /** The state of every message that was not submitted by customer-edge. */
    @Test
    fun `a payment without a known customer is rejected without a notice`() {
        val id = send(customerPayment(accountAnswering { DebtorStanding.REFUSED }).copy(customerPartyId = null)).id
        assertThat(count("select count(*) from swift_outbox where aggregate_id = ?", id)).isEqualTo(1)
        assertThat(notices(id)).isZero()
    }

    @Test
    fun `a caller other than customer-edge cannot name the customer`() {
        val account = accountAnswering { DebtorStanding.REFUSED }
        val id = given().contentType("application/json").header("X-Customer-Party-Id", UUID.randomUUID().toString())
            .body(
                """{"idempotencyKey":"${UUID.randomUUID()}","messageType":"MT103","senderBic":"OPBKCZPP",
                "receiverBic":"DEUTDEFF","transactionReference":"CN-HTTP","valueDate":"20261022","currency":"EUR",
                "amountMinorUnits":125000,"orderingCustomerAccountId":"$account","orderingCustomerName":"Alice",
                "beneficiaryAccount":"GB33BUKB20201555555555","beneficiaryName":"Bob","chargeCode":"SHA",
                "priority":"NORMAL"}""",
            )
            .post("/api/v1/swift").then().statusCode(201).extract().jsonPath().getUUID("id")
        assertThat(count("select count(*) from swift_messages where id = ? and customer_party_id is null", id))
            .isEqualTo(1)
        assertThat(notices(id)).isZero()
    }

    private fun accountAnswering(answer: () -> DebtorStanding): UUID =
        UUID.randomUUID().also { StubAccountStandingPort.answers[it] = answer }

    private fun send(command: SendSwiftCommand): SwiftMessage = onContext { useCase.send(command) }

    private fun notices(id: UUID): Int = count(NOTICE, id)

    private fun await(id: UUID, status: String) {
        val row = "select count(*) from swift_messages where id = ? and status = '$status'"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (count(row, id) == 0 && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
        assertThat(count(row, id)).describedAs("message reached %s", status).isEqualTo(1)
    }

    private fun count(sql: String, id: UUID): Int = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.setObject(1, id)
            s.executeQuery().use { r ->
                check(r.next())
                r.getInt(1)
            }
        }
    }

    private fun <T> onContext(block: suspend () -> T): T =
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { block() } }

    private companion object {
        val ANNA = StaffIdentity("anna", "person-anna", strongAuth = true)
        val BEN = StaffIdentity("ben", "person-ben", strongAuth = true)
        const val CLAIM_AGE_SECONDS = 3_600L
        const val NOTICE =
            "select count(*) from swift_outbox where aggregate_id = ? and event_type = '$CUSTOMER_NOTICE_EVENT_TYPE'"
        const val WAIT_SECONDS = 30L
        const val POLL_MS = 100L
        const val SETTLE_MS = 3_000L
    }
}

/** An MT103 as customer-edge submits it, with the customer named. */
internal fun customerPayment(account: UUID) = SendSwiftCommand(
    idempotencyKey = UUID.randomUUID().toString(),
    messageType = SwiftMessageType.MT103,
    senderBic = "OPBKCZPP",
    receiverBic = "DEUTDEFF",
    transactionReference = "CN-${UUID.randomUUID().toString().take(10)}",
    relatedReference = null,
    valueDate = "20261022",
    amount = SwiftMessage.moneyOfMinorUnits(125000, "EUR"),
    orderingCustomerAccount = "DE89370400440532013000",
    orderingCustomerAccountId = account,
    orderingCustomerName = "Alice",
    beneficiaryAccount = "GB33BUKB20201555555555",
    beneficiaryName = "Bob",
    remittanceInfo = null,
    customerPartyId = UUID.randomUUID(),
    createdBy = "service-account-openbank-edge",
)

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.openbank.domestic.application.port.out.DomesticPaymentRepository
import com.openbank.domestic.domain.model.DomesticPaymentStatus
import com.openbank.domestic.infrastructure.approval.PostgresApprovalStore
import com.openbank.libs.approval.ApprovalLimitExceededException
import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.InvalidApprovalStateException
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.authz.AuthzDecision
import com.openbank.libs.authz.AuthzQuery
import com.openbank.libs.authz.PolicyDecisionPoint
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import com.openbank.libs.vertx.runOnSafeVertxContext
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured
import io.restassured.response.Response
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.reactive.messaging.Message
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * The PostgreSQL approval store (`openbank.approval.store=postgres`, dormant by default) on real
 * Postgres. The HTTP cases drive the real four-eyes interceptor over the one gated action of this
 * service, `PATCH /{paymentId}/status`; [StatusTransitionFourEyesPdp] stands in for the OPA sidecar.
 */
@QuarkusTest
@TestProfile(DurableApprovalStoreIT.Profile::class)
class DurableApprovalStoreIT {
    class Profile : QuarkusTestProfile {
        // Resources of other domestic tests are global, and one of them switches the outbox dispatcher
        // off. That would leave the publication test with nothing to inspect.
        override fun disableGlobalTestResources(): Boolean = true

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> = listOf(
            QuarkusTestProfile.TestResourceEntry(DomesticPaymentBootSmokeIT.InMemoryKafkaResource::class.java),
            QuarkusTestProfile.TestResourceEntry(
                PostgresRedisTestResource::class.java,
                mapOf("db" to "openbank_domestic_payment_it"),
            ),
        )

        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.approval.store" to "postgres",
            PostgresApprovalStore.MAX_PENDING_CONFIG_KEY to "3",
            "authz.enforce" to "true",
            "authz.four-eyes.enforce" to "true",
            "openbank.outbox.dispatch-enabled" to "true",
            "openbank.outbox.poll-interval" to "1s",
        )

        override fun getEnabledAlternatives(): Set<Class<*>> = setOf(StatusTransitionFourEyesPdp::class.java)
    }

    /**
     * Allows everything and flags only the status transition, as `rules.yaml: four_eyes.verbs` does.
     * Flagging more would also pause payment creation and the checker's own decision.
     */
    @Alternative
    @ApplicationScoped
    class StatusTransitionFourEyesPdp : PolicyDecisionPoint {
        override suspend fun allow(query: AuthzQuery) =
            AuthzDecision(allow = true, attributes = mapOf("four_eyes_required" to (query.action == GATED_ACTION)))
    }

    @Inject
    lateinit var store: ApprovalStore

    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var payments: DomesticPaymentRepository

    @Inject
    @field:jakarta.enterprise.inject.Any
    lateinit var connector: InMemoryConnector

    @BeforeEach
    fun `start from an empty postgres store`() {
        assertThat(store).isInstanceOf(PostgresApprovalStore::class.java)
        update("DELETE FROM domestic_operator_approvals")
    }

    // --- transitions -------------------------------------------------------------------------

    @Test
    fun `a different login for the same verified maker cannot approve a domestic transition`() {
        val parked = runOnSafeVertxContext {
            store.createByPerson(GATED_ACTION, "resource", "maker", "person-a")
        }
        assertThat(find(parked.id)?.makerPersonId).isEqualTo("person-a")
        for (disposition in listOf(true, false)) {
            assertThatThrownBy {
                runOnSafeVertxContext { store.decideByPerson(parked.id, "second-login", "person-a", disposition) }
            }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
        }
        val checker = runOnSafeVertxContext {
            store.decideByPerson(parked.id, "checker", "person-b", true)
        }
        assertThat(checker?.status).isEqualTo(ApprovalStatus.APPROVED)
    }

    @Test
    fun `approval preserves request binding and admits its checker only`() {
        val binding = ApprovalRequestBinding("a".repeat(64), "Domestic payment")
        val pending = runOnSafeVertxContext { store.create("payment.approve", "payment-1", "maker", binding = binding) }
        assertThat(find(pending.id)?.requestFingerprint).isEqualTo(binding.fingerprint)
        assertThatThrownBy { decide(pending.id, "maker", approve = true) }
            .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        decide(pending.id, "checker", approve = true)

        assertThat(claim(pending.id)?.status).isEqualTo(ApprovalStatus.EXECUTED)
        assertThat(find(pending.id)?.decidedBy).isEqualTo("checker")
    }

    @Test
    fun `concurrent claims of one approval admit exactly one`() {
        repeat(RACE_ROUNDS) { round ->
            val id = pending("maker-$round").id
            decide(id, "checker", approve = true)

            val claims = race({ claim(id) }, { claim(id) })

            assertThat(claims.mapNotNull { it?.status })
                .describedAs("round %d: claims that were accepted", round)
                .containsExactly(ApprovalStatus.EXECUTED)
        }
    }

    @Test
    fun `concurrent approve and reject record exactly one decision`() {
        repeat(RACE_ROUNDS) { round ->
            val id = pending("maker-$round").id

            val decisions = race(
                { decide(id, "approver", approve = true) },
                { decide(id, "rejecter", approve = false) },
            ).filterNotNull()

            assertThat(decisions).describedAs("round %d: decisions that were accepted", round).hasSize(1)
            val stored = checkNotNull(find(id))
            assertThat(stored.status to stored.decidedBy)
                .describedAs("round %d: the stored decision is the accepted one", round)
                .isEqualTo(decisions.single().status to decisions.single().decidedBy)
        }
    }

    @Test
    fun `the database itself refuses a maker recorded as their own checker`() {
        val id = pending("maker").id
        val decided = "UPDATE domestic_operator_approvals SET status = 'APPROVED', decided_at = now(), decided_by = ?"

        assertThatThrownBy { update("$decided WHERE id = ?", "maker", UUID.fromString(id)) }
            .isInstanceOfSatisfying(SQLException::class.java) { assertThat(it.sqlState).isEqualTo(CHECK_VIOLATION) }
        assertThat(update("$decided WHERE id = ?", "checker", UUID.fromString(id))).isEqualTo(1)
    }

    // --- expiry ------------------------------------------------------------------------------

    @Test
    fun `an expired approval can be neither decided nor claimed`() {
        val undecided = pending("maker").id
        val approved = pending("maker").id.also { decide(it, "checker", approve = true) }
        listOf(undecided, approved).forEach { expire(it, Duration.ofSeconds(1)) }

        assertThat(decide(undecided, "checker", approve = true)).isNull()
        assertThat(claim(approved)).isNull()
        assertThat(find(approved)).isNull()
        assertThat(runOnSafeVertxContext { store.findPending() }).isEmpty()

        assertThat(storedStatus(undecided)).isEqualTo("PENDING")
        assertThat(storedStatus(approved)).isEqualTo("APPROVED")
    }

    @Test
    @TestSecurity(user = CHECKER, roles = ["ROLE_OPERATOR"])
    fun `a checker deciding over HTTP gets 404 for an expired approval and 200 for a live one`() {
        val expired = pending("maker").id.also { expire(it, Duration.ofSeconds(1)) }
        val live = pending("maker").id

        assertThat(decideOverHttp(expired).statusCode).isEqualTo(404)
        assertThat(storedStatus(expired)).isEqualTo("PENDING")
        assertThat(decideOverHttp(live).statusCode).isEqualTo(200)
        assertThat(find(live)?.decidedBy).isEqualTo(CHECKER)
    }

    @Test
    fun `the scheduled purge deletes only approvals more than a day past expiry`() {
        val purged = listOf(
            pending("purged-pending").id,
            pending("purged-executed").id.also {
                decide(it, "checker", approve = true)
                claim(it)
            },
        )
        val recentlyExpired = pending("recent").id
        val live = pending("live").id
        // One transaction: no tick of the scheduler can see only part of this fixture.
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            val ages = purged.associateWith { Duration.ofHours(25) } + (recentlyExpired to Duration.ofHours(23))
            ages.forEach { (id, age) ->
                connection.prepareStatement(EXPIRE_SQL).use {
                    it.setString(1, age.toString())
                    it.setObject(2, UUID.fromString(id))
                    it.executeUpdate()
                }
            }
            connection.commit()
        }

        // The real once-a-minute trigger, not a direct call: only the scheduler shows that the
        // method works on the thread and context the scheduler gives it.
        val deadline = Instant.now().plus(PURGE_WAIT)
        while (purged.any { storedStatus(it) != null } && Instant.now().isBefore(deadline)) Thread.sleep(POLL_MS)

        assertThat(purged.map(::storedStatus)).describedAs("purged within %s", PURGE_WAIT).containsOnlyNulls()
        assertThat(storedStatus(recentlyExpired)).isEqualTo("PENDING")
        assertThat(storedStatus(live)).isEqualTo("PENDING")
    }

    // --- pending limit -----------------------------------------------------------------------

    @Test
    fun `the pending limit holds per maker and action under concurrent creates`() {
        val held = List(MAX_PENDING - 1) { pending("maker").id }

        val created = race({ createUnlessLimited("maker") }, { createUnlessLimited("maker") }).filterNotNull()

        assertThat(created).describedAs("one slot was free").hasSize(1)
        assertThatThrownBy { pending("maker") }.isInstanceOf(ApprovalLimitExceededException::class.java)
        pending("another-maker")
        runOnSafeVertxContext { store.create("another.action", "resource", "maker") }

        decide(held[0], "checker", approve = false)
        pending("maker")
        assertThatThrownBy { pending("maker") }.isInstanceOf(ApprovalLimitExceededException::class.java)
        expire(held[1], Duration.ofSeconds(1))
        pending("maker")
    }

    // --- the gated request over HTTP ---------------------------------------------------------

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `an approval does not satisfy a request whose arguments differ`() {
        val payment = createPayment()
        val approval = approvedTransition(payment, "CANCELLED")

        val altered = transition(payment, "VALIDATED", approval)

        assertPausedAgain(altered, approval)
        assertThat(storedStatus(approval)).describedAs("the mismatch must not consume it").isEqualTo("APPROVED")
        assertThat(statusChanges(payment)).isZero()

        assertThat(transition(payment, "CANCELLED", approval).statusCode).isEqualTo(200)
        assertThat(storedStatus(approval)).isEqualTo("EXECUTED")
        assertThat(paymentStatus(payment)).isEqualTo("CANCELLED")
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `after a claim without an effect the retry is refused and a new approval executes once`() {
        val payment = createPayment()
        val lost = approvedTransition(payment, "CANCELLED")
        // What a crash between the two transactions leaves behind: the claim is committed, the
        // handler never ran.
        claim(lost)
        assertThat(paymentStatus(payment)).isEqualTo("RECEIVED")

        val retry = transition(payment, "CANCELLED", lost)

        val replacement = assertPausedAgain(retry, lost)
        assertThat(paymentStatus(payment)).isEqualTo("RECEIVED")
        assertThat(statusChanges(payment)).isZero()

        approveTransition(replacement)
        assertThat(transition(payment, "CANCELLED", replacement).statusCode).isEqualTo(200)
        assertPausedAgain(transition(payment, "CANCELLED", replacement), replacement)
        assertPausedAgain(transition(payment, "CANCELLED", lost), lost)
        assertThat(paymentStatus(payment)).isEqualTo("CANCELLED")
        assertThat(statusChanges(payment)).describedAs("executed exactly once").isEqualTo(1)
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `the spent approval is recorded with the change and never published`() {
        val payment = createPayment()
        val approval = approvedTransition(payment, "CANCELLED")
        assertThat(transition(payment, "CANCELLED", approval).statusCode).isEqualTo(200)
        assertThat(approvalsOfStatusChanges(payment)).containsExactly(approval)

        val published = publishedStatusChange(payment)

        assertThat(published.payload).doesNotContain(approval).doesNotContainIgnoringCase("approval")
        val headers = published.getMetadata(OutgoingKafkaRecordMetadata::class.java).orElseThrow().headers
        assertThat(headers.map { it.key() to it.value().decodeToString() })
            .isNotEmpty()
            .noneMatch { (key, value) -> key.contains("approval", ignoreCase = true) || value.contains(approval) }
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `reconciliation lists the claim without a status change and not the healthy one`() {
        val payment = createPayment()
        val healthy = approvedTransition(payment, "VALIDATED")
        assertThat(transition(payment, "VALIDATED", healthy).statusCode).isEqualTo(200)
        val orphan = approvedTransition(payment, "CANCELLED").also { claim(it) }
        // A second claim that stays recent: the query must not report a request that may still be running.
        approvedTransition(payment, "CANCELLED").also { claim(it) }
        assertThat(unreconciledClaims()).describedAs("every claim is still recent").isEmpty()

        backdateChanges(payment, "30 minutes")
        backdateClaim(healthy, "30 minutes")
        backdateClaim(orphan, "10 minutes")

        assertThat(approvalsOfStatusChanges(payment)).containsExactly(healthy)
        assertThat(unreconciledClaims()).containsExactly(UnreconciledClaim(orphan, payment, "VALIDATED", false))
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `a replacement approved and executed within minutes does not hide the lost claim`() {
        val payment = createPayment()
        val lost = approvedTransition(payment, "CANCELLED").also { claim(it) }
        val replacement = assertPausedAgain(transition(payment, "CANCELLED", lost), lost)
        approveTransition(replacement)
        assertThat(transition(payment, "CANCELLED", replacement).statusCode).isEqualTo(200)

        // The remedy as it really happens: the second attempt lands a minute after the lost one.
        backdateClaim(lost, "11 minutes")
        backdateClaim(replacement, "10 minutes")
        backdateChanges(payment, "10 minutes")

        assertThat(approvalsOfStatusChanges(payment)).containsExactly(replacement)
        assertThat(unreconciledClaims()).containsExactly(UnreconciledClaim(lost, payment, "CANCELLED", true))
    }

    @Test
    @TestSecurity(user = MAKER, roles = ["ROLE_PAYMENTS"])
    @OidcSecurity(
        claims = [
            Claim(key = "azp", value = "openbank-admin-ui"),
            Claim(key = "sub", value = MAKER),
            Claim(key = "preferred_username", value = MAKER),
            Claim(key = "person_id", value = "person-maker"),
        ],
    )
    fun `a status change by the payment workflow names no approval and does not hide the lost claim`() {
        val payment = createPayment()
        val lost = approvedTransition(payment, "CANCELLED").also { claim(it) }
        // The write every workflow activity makes: the same event, through the port, with no approval.
        runOnSafeVertxContext {
            val current = checkNotNull(payments.findById(payment))
            payments.update(
                current.transitionTo(DomesticPaymentStatus.VALIDATED, clock = Clock.systemUTC()),
                OutboxMessage(aggregateId = payment, eventType = STATUS_CHANGED, payload = "{}"),
            )
        }

        backdateClaim(lost, "11 minutes")
        backdateChanges(payment, "10 minutes")

        assertThat(approvalsOfStatusChanges(payment)).containsExactly(null)
        assertThat(unreconciledClaims()).containsExactly(UnreconciledClaim(lost, payment, "VALIDATED", true))
    }

    // --- fixture -----------------------------------------------------------------------------

    private fun pending(maker: String): PendingApproval =
        runOnSafeVertxContext { store.create("payment.approve", "payment-1", maker) }

    private fun createUnlessLimited(maker: String): PendingApproval? = try {
        pending(maker)
    } catch (_: ApprovalLimitExceededException) {
        null
    }

    private fun find(id: String) = runOnSafeVertxContext { store.find(id) }

    private fun decide(id: String, checker: String, approve: Boolean) =
        runOnSafeVertxContext { store.decide(id, checker, approve) }

    private fun claim(id: String) = runOnSafeVertxContext { store.markExecuted(id) }

    /** Both calls released together; a call the store refuses for its state yields null. */
    private fun race(vararg calls: () -> PendingApproval?): List<PendingApproval?> {
        val start = CyclicBarrier(calls.size)
        return calls.map { call ->
            CompletableFuture.supplyAsync {
                start.await(RACE_START_SECONDS, TimeUnit.SECONDS)
                try {
                    call()
                } catch (_: InvalidApprovalStateException) {
                    null
                }
            }
        }.map { it.join() }
    }

    private fun createPayment(): UUID = RestAssured.given()
        .contentType("application/json")
        .header("Idempotency-Key", "durable-approval-it-${UUID.randomUUID()}")
        .body(
            """
            {
              "debtorAccountId": "${UUID.randomUUID()}",
              "debtorAccountNumber": "1234567899",
              "debtorBankCode": "0800",
              "debtorName": "Alice Example",
              "creditorAccountNumber": "9876543211",
              "creditorBankCode": "0100",
              "creditorName": "Brno Utility",
              "amount": 40.00,
              "currency": "CZK",
              "priority": "STANDARD",
              "endToEndId": "E2E-APPROVAL-IT"
            }
            """.trimIndent(),
        )
        .post("/api/v1/domestic-payments")
        .then().statusCode(201).extract()
        .let { UUID.fromString(it.jsonPath().getString("id")) }

    private fun transition(payment: UUID, target: String, approval: String? = null): Response = RestAssured.given()
        .contentType("application/json")
        .apply { approval?.let { header("X-Approval-Id", it) } }
        .body("""{"targetStatus":"$target"}""")
        .patch("/api/v1/domestic-payments/$payment/status")

    /** The maker's paused request, approved by another operator and ready to be retried. */
    private fun approvedTransition(payment: UUID, target: String): String {
        val paused = transition(payment, target)
        assertThat(paused.statusCode).isEqualTo(PAUSED)
        return paused.jsonPath().getString("approvalId").also(::approveTransition)
    }

    private fun approveTransition(id: String) {
        val approved = runOnSafeVertxContext { store.decideByPerson(id, CHECKER, "person-checker", true) }
        assertThat(approved?.status).isEqualTo(ApprovalStatus.APPROVED)
    }

    private fun assertPausedAgain(response: Response, refused: String): String {
        assertThat(response.statusCode).isEqualTo(PAUSED)
        return response.jsonPath().getString("approvalId").also { assertThat(it).isNotBlank().isNotEqualTo(refused) }
    }

    private fun decideOverHttp(id: String): Response = RestAssured.given()
        .contentType("application/json")
        .body("""{"approve":true}""")
        .patch("/api/v1/domestic-payments/approvals/$id")

    private fun expire(id: String, ago: Duration) = update(EXPIRE_SQL, ago.toString(), UUID.fromString(id))

    private fun backdateClaim(id: String, by: String) = update(
        "UPDATE domestic_operator_approvals SET claimed_at = claimed_at - ?::interval WHERE id = ?",
        by,
        UUID.fromString(id),
    )

    private fun backdateChanges(payment: UUID, by: String) = update(
        "UPDATE domestic_payment_outbox SET created_at = created_at - ?::interval WHERE aggregate_id = ?",
        by,
        payment,
    )

    /** The approval recorded with each status change of [payment], oldest first; null where none was spent. */
    private fun approvalsOfStatusChanges(payment: UUID): List<String?> = dataSource.connection.use { connection ->
        connection.readRows(
            "SELECT consumed_approval_id FROM domestic_payment_outbox " +
                "WHERE aggregate_id = ? AND event_type = ? ORDER BY id",
            payment,
            STATUS_CHANGED,
        ) { it.getString(1) }
    }

    /** The status change as the real outbox dispatcher hands it to the Kafka channel. */
    private fun publishedStatusChange(payment: UUID): Message<String> {
        val sink = connector.sink<String>("events-out")
        val deadline = Instant.now().plus(PUBLISH_WAIT)
        while (true) {
            sink.received()
                .firstOrNull { payment.toString() in it.payload && "CANCELLED" in it.payload }
                ?.let { return it }
            check(Instant.now().isBefore(deadline)) { "no status change of $payment published within $PUBLISH_WAIT" }
            Thread.sleep(POLL_MS)
        }
    }

    private fun storedStatus(id: String): String? =
        single("SELECT status FROM domestic_operator_approvals WHERE id = ?", UUID.fromString(id))

    private fun paymentStatus(payment: UUID): String? =
        single("SELECT status FROM domestic_payments WHERE payment_id = ?", payment)

    private fun statusChanges(payment: UUID): Int = checkNotNull(
        single(
            "SELECT count(*) FROM domestic_payment_outbox " +
                "WHERE aggregate_id = ? AND event_type = '$STATUS_CHANGED'",
            payment,
        ),
    ).toInt()

    private data class UnreconciledClaim(
        val approval: String,
        val payment: UUID,
        val paymentStatus: String,
        val changedSince: Boolean,
    )

    /** Runs the shipped operator query as is, in a read-only transaction. */
    private fun unreconciledClaims(): List<UnreconciledClaim> = dataSource.connection.use { connection ->
        val sql = checkNotNull(javaClass.getResource(RECONCILIATION_QUERY)).readText()
        connection.autoCommit = false
        connection.isReadOnly = true
        try {
            connection.readRows(sql) {
                UnreconciledClaim(
                    it.getString("approval_id"),
                    UUID.fromString(it.getString("payment_id")),
                    it.getString("payment_status"),
                    it.getObject("next_status_change_at") != null,
                )
            }
        } finally {
            connection.rollback()
            connection.isReadOnly = false
        }
    }

    private fun update(sql: String, vararg arguments: Any): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }

    private fun single(sql: String, argument: UUID): String? = dataSource.connection.use { connection ->
        connection.readRows(sql, argument) { it.getString(1) }.firstOrNull()
    }

    private fun <T> Connection.readRows(sql: String, vararg arguments: Any, read: (ResultSet) -> T): List<T> =
        prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeQuery().use { rows ->
                generateSequence { if (rows.next()) rows else null }.map(read).toList()
            }
        }

    private companion object {
        const val GATED_ACTION = "domestic-payment.transitionStatus"
        const val STATUS_CHANGED = "domestic.payment.status-changed"
        const val MAKER = "00000000-0000-0000-0000-000000000099"
        const val CHECKER = "00000000-0000-0000-0000-000000000098"
        const val RECONCILIATION_QUERY = "/db/reconciliation/approval-claims-without-status-change.sql"
        const val EXPIRE_SQL = "UPDATE domestic_operator_approvals " +
            "SET created_at = now() - interval '3 days', expires_at = now() - ?::interval WHERE id = ?"
        const val CHECK_VIOLATION = "23514"
        const val PAUSED = 202
        const val MAX_PENDING = 3
        const val RACE_ROUNDS = 10
        const val RACE_START_SECONDS = 5L
        const val POLL_MS = 500L
        val PUBLISH_WAIT: Duration = Duration.ofSeconds(60)
        val PURGE_WAIT: Duration = Duration.ofSeconds(90)
    }
}

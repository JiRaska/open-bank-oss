// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.integration

import com.openbank.delegation.application.port.out.McpOperatorAudit
import com.openbank.delegation.application.port.out.McpOperatorStore
import com.openbank.delegation.application.usecase.McpOperatorService
import com.openbank.delegation.domain.event.McpRevocationReason
import com.openbank.delegation.domain.model.BreakGlassReviewState
import com.openbank.delegation.domain.model.McpClientActionOperation
import com.openbank.delegation.domain.model.McpClientLock
import com.openbank.delegation.domain.model.McpOperatorConflict
import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.delegation.infrastructure.persistence.repository.HOSTED_PAYMENT_PROPOSAL_SCOPE
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.delegation.it.PostgresTestResource
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.governance.ProposalState
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * ADR-0384 D4 store behaviour against a real Postgres: the races and atomicity the unit tests and
 * the HTTP IT cannot see. Connections are activated through the real connect store.
 */
@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class McpOperatorStoreIT {
    @Inject
    lateinit var requests: McpConnectRequestStore

    @Inject
    lateinit var store: McpOperatorStore

    @Inject
    lateinit var service: McpOperatorService

    @Inject
    lateinit var pool: Pool

    @Test
    fun `a suspended client cannot activate a new connection`(): Unit = onEventLoop {
        val client = "it-suspended-${UUID.randomUUID().toString().take(8)}"
        val staged = stage(client)
        service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)

        assertThat(requests.activate(staged, reference(), null)).isNull()
        assertThat(grantCount(client)).isZero()
    }

    @Test
    fun `an activation racing a suspension never commits after the stop`() {
        val client = "it-race-${UUID.randomUUID().toString().take(8)}"
        val staged = onEventLoop { stage(client) }
        // A plain JDBC transaction holds the client lock with nothing else in it. The SHIPPED suspend
        // path queues on that lock first and the activation queues behind it; releasing the holder
        // lets Postgres grant them in queue order, so the suspension commits before activation decides.
        // use {} closes (and so rolls back) the holder even when a wait below fails.
        val (suspension, activation) = holdClientLock(client).use { holder ->
            val suspending = CompletableFuture.supplyAsync {
                onEventLoop { service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE) }
            }
            awaitLockWaiters(client, 1)
            val activating = CompletableFuture.supplyAsync {
                onEventLoop { requests.activate(staged, reference(), null) }
            }
            awaitLockWaiters(client, 2)
            holder.commit()
            suspending to activating
        }

        assertThat(suspension.get(DECIDE_TIMEOUT_SECONDS, TimeUnit.SECONDS).changed).isTrue()
        assertThat(activation.get(DECIDE_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNull()
        assertThat(onEventLoop { grantCount(client) }).isZero()
    }

    @Test
    fun `two checkers deciding at once execute the action exactly once`() {
        val client = "it-decide-${UUID.randomUUID().toString().take(8)}"
        val proposal = onEventLoop {
            service.propose(
                client,
                McpClientActionOperation.BULK_REVOKE,
                McpOperatorReasonCode.CLIENT_COMPROMISED,
                "alice",
                "k-$client",
            )
        }
        // Each checker on its own thread and Vert.x context, as two requests would be: a shared
        // reactive session cannot run two transactions at once.
        val outcomes = listOf("bob", "carol").map { checker ->
            CompletableFuture.supplyAsync {
                runCatching { onEventLoop { service.decide(proposal.id, checker, true, "confirmed") } }
            }
        }.map { it.get(DECIDE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

        assertThat(outcomes.count { it.isSuccess }).describedAs(outcomes.toString()).isEqualTo(1)
        assertThat(outcomes.single { it.isFailure }.exceptionOrNull()).isInstanceOf(McpOperatorConflict::class.java)
        onEventLoop {
            assertThat(store.findApproval(proposal.id)!!.state).isEqualTo(ProposalState.EXECUTED)
        }
        assertThat(outboxCount("McpOperatorActionRecorded", "delegation.mcpClientAction.decide", client)).isEqualTo(1)
    }

    @Test
    fun `the database refuses a checker equal to the maker even past the service`(): Unit = onEventLoop {
        val client = "it-self-${UUID.randomUUID().toString().take(8)}"
        val proposal = service.propose(
            client,
            McpClientActionOperation.BULK_REVOKE,
            McpOperatorReasonCode.CLIENT_COMPROMISED,
            "alice",
            "k-$client",
        )
        assertThat(runCatching { service.decide(proposal.id, "alice", true, "self") }.exceptionOrNull())
            .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        val direct = runCatching {
            jdbc().use { c ->
                c.prepareStatement("UPDATE mcp_client_action_approvals SET decided_by = proposed_by WHERE id = ?").use {
                    it.setObject(1, proposal.id)
                    it.executeUpdate()
                }
            }
        }
        assertThat(direct.exceptionOrNull()).hasMessageContaining("mcp_client_action_checker_differs")
    }

    @Test
    fun `a bulk revoke closes connections and in-flight connect ceremonies, but does not suspend`(): Unit =
        onEventLoop {
            val client = "it-bulk-${UUID.randomUUID().toString().take(8)}"
            val active = requireNotNull(requests.activate(stage(client), reference(), null)).connectionId
            val inFlight = stage(client)
            val proposal = service.propose(
                client,
                McpClientActionOperation.BULK_REVOKE,
                McpOperatorReasonCode.CLIENT_COMPROMISED,
                "alice",
                "k-$client",
            )
            service.decide(proposal.id, "bob", true, "confirmed")

            assertThat(connectionRevoked(active)).isTrue()
            assertThat(requests.activate(inFlight, reference(), null)).isNull()
            assertThat(store.isSuspended(client)).isFalse()
            // A fresh ceremony, with fresh consent, may connect again.
            assertThat(requests.activate(stage(client), reference(), null)).isNotNull()
        }

    @Test
    fun `an operator revoke of a synthetic customer's connection stays synthetic downstream`(): Unit = onEventLoop {
        val client = "it-synth-${UUID.randomUUID().toString().take(8)}"
        val connection = requireNotNull(
            requests.activate(stage(client, synthetic = true), reference(), null),
        ).connectionId
        store.revokeConnection(
            connection,
            McpRevocationReason.OPERATOR,
            McpOperatorAudit("delegation.operatorRevoke", "alice", "FALSE_POSITIVE", Instant.now()),
        )
        val tainted = jdbc().use { c ->
            c.prepareStatement(
                "SELECT bool_and(synthetic) FROM delegation_outbox WHERE event_type IN " +
                    "('McpClientGrantActivated', 'McpClientGrantRevoked') AND payload LIKE ?",
            ).use {
                it.setString(1, "%$client%")
                it.executeQuery().use { rs ->
                    rs.next()
                    rs.getBoolean(1)
                }
            }
        }
        assertThat(tainted).isTrue()
    }

    @Test
    fun `a change whose audit record cannot be written does not commit`(): Unit = onEventLoop {
        val client = "it-audit-${UUID.randomUUID().toString().take(8)}"
        jdbc().use { c ->
            c.createStatement().use {
                it.execute(
                    """
                    CREATE OR REPLACE FUNCTION it_no_audit() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                    BEGIN
                        IF NEW.event_type = 'McpOperatorActionRecorded' AND NEW.payload LIKE '%$client%' THEN
                            RAISE EXCEPTION 'audit store unavailable';
                        END IF;
                        RETURN NEW;
                    END ${'$'}${'$'};
                    CREATE TRIGGER it_no_audit BEFORE INSERT ON delegation_outbox
                        FOR EACH ROW EXECUTE FUNCTION it_no_audit();
                    """.trimIndent(),
                )
            }
        }
        try {
            val result = runCatching { service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE) }
            assertThat(result.isFailure).isTrue()
            assertThat(store.isSuspended(client)).isFalse()
            assertThat(store.findSuspension(client)).isNull()
        } finally {
            jdbc().use { c ->
                c.createStatement().use { it.execute("DROP TRIGGER it_no_audit ON delegation_outbox") }
            }
        }
    }

    @Test
    fun `a suspension stops the client's live refresh families until it is lifted`(): Unit = onEventLoop {
        val client = "it-family-${UUID.randomUUID().toString().take(8)}"
        val staged = stage(client)
        val family = reference()
        requireNotNull(requests.activate(staged, family, null))
        assertThat(requests.activeFamily(staged.binding, family)).isNotNull()

        service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)
        assertThat(requests.activeFamily(staged.binding, family)).isNull()
        assertThat(requests.activate(staged, family, null)).isNull()

        setSuspension(client, "ACTIVE")
        assertThat(requests.activeFamily(staged.binding, family)).isNotNull()
        assertThat(requests.activate(staged, family, null)).isNotNull()
    }

    @Test
    fun `a bulk revoke racing an activation leaves the in-flight ceremony unable to activate`() {
        val client = "it-bulkrace-${UUID.randomUUID().toString().take(8)}"
        val staged = onEventLoop { stage(client) }
        val proposal = onEventLoop {
            service.propose(
                client,
                McpClientActionOperation.BULK_REVOKE,
                McpOperatorReasonCode.CLIENT_COMPROMISED,
                "alice",
                "k-$client",
            )
        }
        // The SHIPPED decide path executes the bulk revoke; it queues on the held client lock first and
        // the activation queues behind it.
        // use {} closes (and so rolls back) the holder even when a wait below fails.
        val (decision, activation) = holdClientLock(client).use { holder ->
            val deciding = CompletableFuture.supplyAsync {
                onEventLoop { service.decide(proposal.id, "bob", true, "confirmed") }
            }
            awaitLockWaiters(client, 1)
            val activating = CompletableFuture.supplyAsync {
                onEventLoop { requests.activate(staged, reference(), null) }
            }
            awaitLockWaiters(client, 2)
            holder.commit()
            deciding to activating
        }

        decision.get(DECIDE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertThat(activation.get(DECIDE_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNull()
        assertThat(onEventLoop { grantCount(client) }).isZero()
        onEventLoop { assertThat(store.findApproval(proposal.id)!!.state).isEqualTo(ProposalState.EXECUTED) }
    }

    @Test
    fun `a synthetic-only client's suspension is tainted synthetic`(): Unit = onEventLoop {
        val client = "it-synthclient-${UUID.randomUUID().toString().take(8)}"
        requireNotNull(requests.activate(stage(client, synthetic = true), reference(), null))
        service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)
        assertThat(outboxSynthetic("McpClientSuspended", client)).isNotNull().isTrue()
        assertThat(outboxSynthetic("McpOperatorActionRecorded", client)).isNotNull().isTrue()
    }

    @Test
    fun `a repeated suspension changes nothing but is still audited, as NOOP`(): Unit = onEventLoop {
        val client = "it-noop-${UUID.randomUUID().toString().take(8)}"
        assertThat(service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE).changed).isTrue()
        assertThat(service.suspendClient(client, "bob", McpOperatorReasonCode.SUSPECTED_ABUSE).changed).isFalse()
        assertThat(outboxCount("McpOperatorActionRecorded", "breakglass.mcpClientSuspend", client)).isEqualTo(2)
        assertThat(outboxCount("McpOperatorActionRecorded", "NOOP", client)).isEqualTo(1)
    }

    @Test
    fun `no operator write commits without its audit record`(): Unit = onEventLoop {
        val client = "it-auditall-${UUID.randomUUID().toString().take(8)}"
        val connection = requireNotNull(requests.activate(stage(client), reference(), null)).connectionId
        val review =
            requireNotNull(service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE).review)
        val proposal = service.propose(
            client,
            McpClientActionOperation.UNSUSPEND,
            McpOperatorReasonCode.INCIDENT_RESOLVED,
            "alice",
            "k-$client",
        )
        refuseAuditFor(client) {
            assertThat(
                runCatching {
                    service.propose(
                        client,
                        McpClientActionOperation.BULK_REVOKE,
                        McpOperatorReasonCode.CLIENT_COMPROMISED,
                        "alice",
                        "k2-$client",
                    )
                }.isFailure,
            ).isTrue()
            assertThat(store.findApprovalByRequestKey("alice", "k2-$client")).isNull()

            assertThat(runCatching { service.decide(proposal.id, "bob", true, "ok") }.isFailure).isTrue()
            assertThat(store.findApproval(proposal.id)!!.state).isEqualTo(ProposalState.PROPOSED)
            assertThat(store.isSuspended(client)).isTrue()

            assertThat(
                runCatching {
                    service.revokeConnection(connection, "bob", McpOperatorReasonCode.SUSPECTED_ABUSE)
                }.isFailure,
            )
                .isTrue()
            assertThat(connectionRevoked(connection)).isFalse()

            assertThat(
                runCatching { service.closeReview(review.id, "bob", BreakGlassReviewState.CONFIRMED) }.isFailure,
            ).isTrue()
            assertThat(store.listReviews(BreakGlassReviewState.OPEN, 200).any { it.id == review.id }).isTrue()
        }
    }

    @Test
    fun `a client with one real selection is real, so its suspension is not tainted synthetic`(): Unit = onEventLoop {
        val client = "it-mixed-${UUID.randomUUID().toString().take(8)}"
        requireNotNull(requests.activate(stage(client, synthetic = true), reference(), null))
        requireNotNull(requests.activate(stage(client, synthetic = false), reference(), null))
        service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)
        assertThat(outboxSynthetic("McpClientSuspended", client)).isNotNull().isFalse()
        assertThat(outboxSynthetic("McpOperatorActionRecorded", client)).isNotNull().isFalse()
    }

    @Test
    fun `a suspended client's hosted connection admits no payment proposal until lifted`(): Unit = onEventLoop {
        val client = "it-hostedpay-${UUID.randomUUID().toString().take(8)}"
        val staged = stage(client, key = null, scopes = setOf("openid", HOSTED_PAYMENT_PROPOSAL_SCOPE))
        val connection = requireNotNull(requests.activate(staged, reference(), null)).connectionId
        val party = staged.binding.partyId
        assertThat(requests.hostedPaymentProposalAccess(party, client, connection))
            .isEqualTo(McpConnectRequestStore.HostedProposalAccess.ALLOWED)

        service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)
        assertThat(requests.hostedPaymentProposalAccess(party, client, connection))
            .isEqualTo(McpConnectRequestStore.HostedProposalAccess.CLIENT_SUSPENDED)

        setSuspension(client, "ACTIVE")
        assertThat(requests.hostedPaymentProposalAccess(party, client, connection))
            .isEqualTo(McpConnectRequestStore.HostedProposalAccess.ALLOWED)
    }

    @Test
    fun `a suspended client's hosted refresh token does not rotate`(): Unit = onEventLoop {
        // Hosted refresh is admitted only for the bank-hosted client ids, so this test suspends a real
        // one and always lifts the stop again.
        val client = "mcp-bank-hosted-claude"
        val staged = stage(client, key = "H".repeat(43), scopes = setOf("openid", "mcp:hosted:read:90d"))
        val family = reference()
        val initial = hostedRefreshBinding()
        requireNotNull(requests.activate(staged, family, initial))
        val stopped = service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE).changed
        try {
            assertThat(requests.rotateHostedRefresh(staged.binding, family, initial, reference())).isNull()
            assertThat(hostedDigest(family)).isEqualTo(initial.digest)
        } finally {
            if (stopped) setSuspension(client, "ACTIVE")
        }
        assertThat(requests.rotateHostedRefresh(staged.binding, family, initial, reference())).isNotNull()
    }

    @Test
    fun `a hosted refresh rotation racing a suspension never lands after the stop`() {
        val client = "mcp-bank-hosted-chatgpt"
        val family = reference()
        val initial = hostedRefreshBinding()
        val staged = onEventLoop {
            stage(client, key = "R".repeat(43), scopes = setOf("openid", "mcp:hosted:read:90d")).also {
                requireNotNull(requests.activate(it, family, initial))
            }
        }
        try {
            // The SHIPPED suspend path queues on the held client lock first; the rotation's SHARED
            // request queues behind it. Without the shared lock the rotation would not wait at all and
            // would rotate before the suspension commits, so the wait below also accepts "finished".
            val (suspension, rotation) = holdClientLock(client).use { holder ->
                val suspending = CompletableFuture.supplyAsync {
                    onEventLoop { service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE) }
                }
                awaitLockWaiters(client, 1)
                val rotating = CompletableFuture.supplyAsync {
                    onEventLoop { requests.rotateHostedRefresh(staged.binding, family, initial, reference()) }
                }
                awaitLockWaiters(client, 2, rotating)
                holder.commit()
                suspending to rotating
            }

            assertThat(suspension.get(DECIDE_TIMEOUT_SECONDS, TimeUnit.SECONDS).changed).isTrue()
            assertThat(rotation.get(DECIDE_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNull()
            assertThat(hostedDigest(family)).isEqualTo(initial.digest)
        } finally {
            setSuspension(client, "ACTIVE")
        }
    }

    private fun hostedRefreshBinding() = McpConnectRequestStore.HostedRefreshBinding(
        UUID.randomUUID().toString(),
        reference(),
        idleTimeoutSeconds = 2_592_000,
    )

    private suspend fun refuseAuditFor(client: String, block: suspend () -> Unit) {
        jdbc().use { c ->
            c.createStatement().use {
                it.execute(
                    """
                    CREATE OR REPLACE FUNCTION it_no_audit_all() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
                    BEGIN
                        IF NEW.event_type = 'McpOperatorActionRecorded' AND NEW.payload LIKE '%$client%' THEN
                            RAISE EXCEPTION 'audit store unavailable';
                        END IF;
                        RETURN NEW;
                    END ${'$'}${'$'};
                    CREATE TRIGGER it_no_audit_all BEFORE INSERT ON delegation_outbox
                        FOR EACH ROW EXECUTE FUNCTION it_no_audit_all();
                    """.trimIndent(),
                )
            }
        }
        try {
            block()
        } finally {
            jdbc().use { c ->
                c.createStatement().use { it.execute("DROP TRIGGER it_no_audit_all ON delegation_outbox") }
            }
        }
    }

    /** Opens a JDBC transaction that holds [client]'s advisory lock until the caller commits it. */
    private fun holdClientLock(client: String): java.sql.Connection {
        val c = jdbc()
        c.autoCommit = false
        c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").use {
            it.setString(1, McpClientLock.key(client))
            it.executeQuery().close()
        }
        return c
    }

    /** Waits until [count] transactions are queued on [client]'s advisory lock, or [unless] has finished. */
    private fun awaitLockWaiters(client: String, count: Int, unless: CompletableFuture<*>? = null) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DECIDE_TIMEOUT_SECONDS)
        while (lockWaiters(client) < count && unless?.isDone != true) {
            check(System.nanoTime() < deadline) { "fewer than $count waiters queued on the client lock" }
            Thread.sleep(WAITER_POLL_MILLIS)
        }
    }

    private fun lockWaiters(client: String): Int = jdbc().use { c ->
        c.prepareStatement(
            "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted " +
                "AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)",
        ).use {
            it.setString(1, McpClientLock.key(client))
            it.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun hostedDigest(family: String): String? = jdbc().use { c ->
        // Closing the connection closes the statement and result set.
        val query = c.prepareStatement(
            "SELECT hosted_refresh_sha256 FROM mcp_connect_requests WHERE refresh_family_ref = ?",
        )
        query.setString(1, family)
        val rows = query.executeQuery()
        if (rows.next()) rows.getString(1) else null
    }

    private fun setSuspension(client: String, state: String) = jdbc().use { c ->
        c.prepareStatement(
            "UPDATE mcp_client_suspensions SET state = ?, revision = revision + 1 WHERE client_id = ?",
        ).use {
            it.setString(1, state)
            it.setString(2, client)
            it.executeUpdate()
        }
    }

    /** bool_and over the matching outbox rows: null when there are none, so a missing event is not "real". */
    private fun outboxSynthetic(type: String, client: String): Boolean? = jdbc().use { c ->
        c.prepareStatement(
            "SELECT bool_and(synthetic) FROM delegation_outbox WHERE event_type = ? AND payload LIKE ?",
        ).use {
            it.setString(1, type)
            it.setString(2, "%$client%")
            it.executeQuery().use { rs ->
                rs.next()
                rs.getObject(1) as? Boolean
            }
        }
    }

    private suspend fun stage(
        client: String,
        synthetic: Boolean = false,
        key: String? = "J".repeat(43),
        scopes: Set<String> = setOf("openid"),
    ): McpConnectRequestStore.StageBinding {
        val party = UUID.randomUUID()
        val request = McpConnectRequestStore.Request(
            requestRef = reference(),
            partyId = party,
            clientId = client,
            parJkt = key,
            redirectHost = "client.test",
            resource = "https://mcp.test/customer/mcp",
            scopes = scopes,
            // Whole seconds: Postgres keeps microseconds, and register() compares the stored value exactly.
            expiresAt = OffsetDateTime.ofInstant(
                Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.SECONDS),
                ZoneOffset.UTC,
            ),
        )
        val owner = McpConnectRequestStore.Binding(party, client, key)
        val challenge = McpConnectRequestStore.Challenge(UUID.randomUUID(), reference())
        val stage = McpConnectRequestStore.StageBinding(request.requestRef, owner, challenge, reference())
        val selection =
            listOf(McpConnectRequestStore.AccountSelection(UUID.randomUUID(), setOf("ACCOUNT_READ_BALANCES")))
        check(requests.register(request))
        check(requests.select(party, request.requestRef, selection, synthetic))
        check(requests.bindChallenge(request.requestRef, owner, challenge))
        check(requests.stage(stage))
        return stage
    }

    private suspend fun grantCount(client: String): Long = pool.preparedQuery(
        "SELECT count(*) FROM delegation_grants WHERE grantee_client_id = $1",
    ).execute(Tuple.of(client)).awaitSuspending().first().getLong(0)

    private suspend fun connectionRevoked(connection: UUID): Boolean = pool.preparedQuery(
        "SELECT revoked_at IS NOT NULL FROM mcp_connect_requests WHERE connection_id = $1",
    ).execute(Tuple.of(connection)).awaitSuspending().first().getBoolean(0)

    private fun outboxCount(type: String, operation: String, client: String): Int = jdbc().use { c ->
        c.prepareStatement(
            "SELECT count(*) FROM delegation_outbox WHERE event_type = ? AND payload LIKE ? AND payload LIKE ?",
        ).use {
            it.setString(1, type)
            it.setString(2, "%\"$operation\"%")
            it.setString(3, "%$client%")
            it.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun jdbc() = ConfigProvider.getConfig().let { config ->
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private fun reference() = UUID.randomUUID().toString().replace("-", "").repeat(2)

    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) { block() }
    }

    private companion object {
        const val WAITER_POLL_MILLIS = 20L
        const val DECIDE_TIMEOUT_SECONDS = 30L
    }
}

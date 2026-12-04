// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.integration

import com.openbank.delegation.application.port.out.OwnershipVerdict
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.application.usecase.McpOperatorService
import com.openbank.delegation.application.usecase.PaymentProposalService
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.delegation.domain.model.OwnAccountTransferProposalPayload
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.infrastructure.client.RestResourceOwnershipClient
import com.openbank.delegation.it.PostgresTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.mockk.coEvery
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * ADR-0383 D6 over real HTTP + PostgreSQL: who may create, who may decide, and that an approval
 * releases only the exact instruction, once, while the proposal is live and its grant ACTIVE.
 */
@QuarkusTest
@TestProfile(PaymentProposalApiIT.ConnectProfile::class)
@QuarkusTestResource(PaymentProposalApiIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
@Suppress("LargeClass") // shared database and security fixture for the proposal HTTP lifecycle
class PaymentProposalApiIT {

    class ConnectProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.delegation.mcp-connect-enabled" to "true",
            "openbank.delegation.mcp-metric-clients" to CLIENT,
            "openbank.synthetic.trusted-principals" to EDGE,
        )
    }

    class InMemoryKafka : io.quarkus.test.common.QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            io.smallrye.reactive.messaging.memory.InMemoryConnector.switchOutgoingChannelsToInMemory(
                "delegation-events-out",
                "payment-proposal-events-out",
            ) + mapOf("openbank.outbox.dispatch-enabled" to "false")

        override fun stop() = io.smallrye.reactive.messaging.memory.InMemoryConnector.clear()
    }

    @Inject
    lateinit var meters: MeterRegistry

    @Inject
    lateinit var operator: McpOperatorService

    private fun count(stage: String, synthetic: Boolean = false): Double = meters.get("openbank.mcp.customer.proposals")
        .tags("stage", stage, "client", CLIENT, "synthetic", synthetic.toString()).counter().count()

    private fun unknown(stage: String): Double = meters.get("openbank.mcp.customer.proposals.unclassified")
        .tag("stage", stage).counter().count()

    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()

    // ---- mcp-service: create and hosted status ----

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `create requires an Idempotency-Key and replays the first answer for it`() {
        seedGrant()
        val before = unknown("created")
        val knownReal = count("created")
        // A complete, valid request with NO key: only the key requirement can refuse it.
        create(key = "").statusCode(400)
        assertThat(proposalCount()).isZero()
        val key = UUID.randomUUID().toString()
        val first = create(key = key).statusCode(201).extract().path<String>("proposalId")
        create(key = key).statusCode(201).header("X-Idempotency-Replayed", equalTo("true"))
            .body("proposalId", equalTo(first))
        create(key = key, name = "Someone Else").statusCode(409)
        assertThat(unknown("created")).isEqualTo(before + 1)
        assertThat(count("created")).isEqualTo(knownReal)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `mcp creates a PENDING proposal under an active grant, deduplicates, and records an event`() {
        val grant = seedGrant()
        val created = unknown("created")
        val duplicate = unknown("deduplicated")
        val provenSynthetic = count("created", synthetic = true)
        val expired = count("expired", synthetic = true)
        seedProposal(createdAt = Instant.now().minus(25, ChronoUnit.HOURS), grant = grant, synthetic = true)
        val first = create(synthetic = true).statusCode(201).body("status", equalTo("PENDING"))
            .extract().path<String>("proposalId")
        create(synthetic = true).statusCode(200).body("deduplicated", equalTo(true)).body("proposalId", equalTo(first))
        assertThat(unknown("created")).isEqualTo(created + 1)
        assertThat(unknown("deduplicated")).isEqualTo(duplicate + 1)
        assertThat(count("created", synthetic = true)).isEqualTo(provenSynthetic)
        assertThat(count("expired", synthetic = true)).isEqualTo(expired + 1)
        assertThat(outboxCount(UUID.fromString(first), "PaymentProposalCreated", synthetic = false)).isEqualTo(1)
        assertThat(rowStatus(UUID.fromString(first))).isEqualTo("PENDING")
        assertThat(outboxCount(UUID.fromString(first), "PaymentProposalCreated")).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `a limit refusal records the attempt and leaves the proposal count unchanged`() {
        val grant = seedGrant()
        repeat(10) { seedProposal(grant = grant) }
        val before = unknown("refused_limit")
        create(name = "Another beneficiary").statusCode(429)
        assertThat(proposalCount()).isEqualTo(10)
        assertThat(unknown("refused_limit")).isEqualTo(before + 1)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `mcp cannot create without a grant for that client, key and account`() {
        seedGrant()
        create(client = "another-client").statusCode(403)
        create(jkt = "x".repeat(43)).statusCode(403)
        create(debtor = UUID.randomUUID()).statusCode(403)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `mcp cannot read, approve, reject or record execution`() {
        val id = seedProposal()
        val hash = hashOf(id)
        given().get("/api/v1/payment-proposals/$id?partyId=$party").then().statusCode(403)
        decide(id, "approve", hash, party).statusCode(403)
        decide(id, "reject", hash, party).statusCode(403)
        decide(id, "execution", hash, party).statusCode(403)
        assertThat(rowStatus(id)).isEqualTo("PENDING")
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `the free text cannot carry a bidi override`() {
        seedGrant()
        create(name = "Pay‮eman").statusCode(400)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `hosted draft needs its exact owned proposal grant on create and replay`() {
        val ownership = mockk<RestResourceOwnershipClient>()
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account) } returns
            OwnershipVerdict.OWNED
        QuarkusMock.installMockForType(ownership, RestResourceOwnershipClient::class.java)

        val connection = seedConnection(thumbprint = null, proposalScope = true)
        val grant = seedGrant(connection, thumbprint = null)
        seedSelectedOrigin(connection, grant, true)
        val created = count("created", synthetic = true)
        val dpopConnection = seedConnection()
        seedGrant(dpopConnection)
        val readOnlyConnection = seedConnection(thumbprint = null, proposalScope = true)
        seedGrant(readOnlyConnection, thumbprint = null, capability = "ACCOUNT_READ_BALANCES")
        val oldConnection = seedConnection(thumbprint = null)
        seedGrant(oldConnection, thumbprint = null)
        val key = UUID.randomUUID().toString()

        createHosted(connection = null, key = key).statusCode(400)
        createHosted(dpopConnection, key).statusCode(403)
        createHosted(readOnlyConnection, key).statusCode(403)
        createHosted(oldConnection, key).statusCode(403)
        createHosted(connection, key, debtor = UUID.randomUUID()).statusCode(403)
        create(connectionId = connection, key = key).statusCode(403)
        val id = createHosted(connection, key).statusCode(201).body("status", equalTo("PENDING"))
            .extract().path<String>("proposalId")
        val proposalId = UUID.fromString(id)
        assertThat(grantOf(proposalId)).isEqualTo(grant)
        assertHostedStatusBinding(proposalId, connection)
        createHosted(connection, key).statusCode(201).header("X-Idempotency-Replayed", equalTo("true"))
        assertThat(count("created", synthetic = true)).isEqualTo(created + 1)
        assertThat(outboxCount(UUID.fromString(id), "PaymentProposalCreated", synthetic = true)).isEqualTo(1)
        val destination = UUID.randomUUID()
        val transferKey = UUID.randomUUID().toString()
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, destination) } returns
            OwnershipVerdict.NOT_OWNED
        createHosted(connection, transferKey, destination = destination).statusCode(403)
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, destination) } returns
            OwnershipVerdict.OWNED
        createHosted(connection, transferKey, destination = destination).statusCode(201)
            .body("status", equalTo("PENDING"))
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, destination) } returns
            OwnershipVerdict.NOT_OWNED
        createHosted(connection, transferKey, destination = destination).statusCode(403)
        val expiredId = seedProposal(createdAt = Instant.now().minus(25, ChronoUnit.HOURS), grant = grant)
        hostedStatus(expiredId, connection).statusCode(200).body("status", equalTo("EXPIRED"))
        assertThat(rowStatus(expiredId)).isEqualTo("PENDING")
        jdbc().use {
            it.createStatement().executeUpdate("update delegation_grants set status = 'REVOKED' where id = '$grant'")
        }
        createHosted(connection, key).statusCode(403)
        hostedStatus(proposalId, connection).statusCode(404)
        assertThat(rowStatus(proposalId)).isEqualTo("PENDING")
    }

    private fun assertHostedStatusBinding(proposalId: UUID, connection: UUID) {
        val matchingStatus = hostedStatus(proposalId, connection).statusCode(200)
            .body("proposalId", equalTo(proposalId.toString())).body("status", equalTo("PENDING"))
            .extract().jsonPath().getMap<String, Any>("")
        assertThat(matchingStatus.keys).containsExactlyInAnyOrder("proposalId", "status", "expiresAt")
        val unrelatedConnection = seedConnection(thumbprint = null, proposalScope = true)
        seedGrant(unrelatedConnection, thumbprint = null)
        val missing = hostedStatus(UUID.randomUUID(), connection).statusCode(404).extract().asString()
        assertThat(hostedStatus(proposalId, unrelatedConnection).statusCode(404).extract().asString())
            .isEqualTo(missing)
        hostedStatus(proposalId, connection, asParty = UUID.randomUUID()).statusCode(404)
        hostedStatus(proposalId, connection, client = "unrelated").statusCode(404)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `a suspended client's hosted create and status answer 409 CLIENT_SUSPENDED, distinct from a missing scope`() {
        val connection = seedConnection(thumbprint = null, proposalScope = true)
        val grant = seedGrant(connection, thumbprint = null)
        val id = seedProposal(grant = grant, hashOverride = "0".repeat(64))
        val noScope = seedConnection(thumbprint = null)
        seedGrant(noScope, thumbprint = null)
        val before = proposalCount()

        upsertClientSuspension("SUSPENDED")
        try {
            createHosted(connection, UUID.randomUUID().toString()).statusCode(409)
                .body("code", equalTo("CLIENT_SUSPENDED"))
            hostedStatus(id, connection).statusCode(409).body("code", equalTo("CLIENT_SUSPENDED"))
            // A connection without the proposal scope is still refused as before, not as suspended.
            createHosted(noScope, UUID.randomUUID().toString()).statusCode(403)
            assertThat(proposalCount()).isEqualTo(before)
        } finally {
            upsertClientSuspension("ACTIVE")
        }
        hostedStatus(id, connection).statusCode(200).body("status", equalTo("PENDING"))
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `hosted status projects only lifecycle metadata after checking the original grant`() {
        val connection = seedConnection(thumbprint = null, proposalScope = true)
        val grant = seedGrant(connection, thumbprint = null)
        val otherConnection = seedConnection(thumbprint = null, proposalScope = true)
        seedGrant(otherConnection, thumbprint = null)
        val id = seedProposal(grant = grant, hashOverride = "0".repeat(64))

        hostedStatus(id, connection).statusCode(200).body("status", equalTo("PENDING"))
        val missing = hostedStatus(UUID.randomUUID(), otherConnection).statusCode(404).extract().asString()
        assertThat(hostedStatus(id, otherConnection).statusCode(404).extract().asString()).isEqualTo(missing)
        val revoked = onEventLoop { grants.findById(grant) }!!
            .revoke(party, "customer disconnected the client", java.time.OffsetDateTime.now())
        onEventLoop { grants.save(revoked, TestGrantEvent(grant)) }
        assertThat(rowStatus(id)).isEqualTo("REJECTED")
        val staleEligibility = onEventLoop { proposalRepository.findHostedStatus(id, party, CLIENT, setOf(grant)) }
        assertThat(staleEligibility).isNull()
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `hosted status follows committed approval and recorded execution`() {
        val connection = seedConnection(thumbprint = null, proposalScope = true)
        val grant = seedGrant(connection, thumbprint = null)
        val id = seedProposal(grant = grant)
        val hash = hashOf(id)

        val expiresAt = hostedStatus(id, connection).statusCode(200).body("status", equalTo("PENDING"))
            .extract().path<String>("expiresAt")
        // Drive the same transitions as the native routes while the HTTP fixture assumes the MCP identity.
        onEventLoop { proposalService.approve(id, party, hash) }
        hostedStatus(id, connection).statusCode(200).body("status", equalTo("APPROVED"))
        onEventLoop { proposalService.recordExecution(id, party, hash, UUID.randomUUID()) }
        val executed = hostedStatus(id, connection).statusCode(200)
            .body("proposalId", equalTo(id.toString())).body("status", equalTo("EXECUTED"))
            .body("expiresAt", equalTo(expiresAt)).extract().jsonPath().getMap<String, Any>("")
        assertThat(executed.keys).containsExactlyInAnyOrder("proposalId", "status", "expiresAt")
    }

    // ---- customer-edge: read + decide only ----

    @Test
    @TestSecurity(user = "service-account-unrelated", roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "unrelated"),
            Claim(key = "preferred_username", value = "service-account-unrelated"),
        ],
    )
    fun `operator role alone cannot inspect or decide a customer proposal`() {
        val id = seedProposal()
        given().header(HDR, party).get("/api/v1/payment-proposals/$id?partyId=$party").then().statusCode(403)
        decide(id, "approve", hashOf(id), party).statusCode(403)
        assertThat(rowStatus(id)).isEqualTo("PENDING")
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `edge cannot create a proposal`() {
        seedGrant()
        create().statusCode(403)
        hostedStatus(UUID.randomUUID(), UUID.randomUUID()).statusCode(403)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `an approval racing a suspension waits for it and is refused`() {
        val id = seedProposal()
        val hash = hashOf(id)
        // A bare JDBC transaction holds the client lock. The SHIPPED suspend path (McpOperatorService) queues
        // on it first; approve, on the test thread (it carries the test identity), queues behind it. Once
        // both wait, the holder commits and Postgres grants them in queue order: the suspension commits
        // first, so approve must see it.
        val holder = jdbc()
        holder.autoCommit = false
        try {
            holder.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").use {
                it.setString(1, "mcp-client:$CLIENT")
                it.executeQuery().close()
            }
            val suspension = java.util.concurrent.CompletableFuture.supplyAsync {
                onEventLoop { operator.suspendClient(CLIENT, "it-operator", McpOperatorReasonCode.SUSPECTED_ABUSE) }
            }
            awaitLockWaiters(1)
            val committer = Thread {
                awaitLockWaiters(2)
                holder.commit()
            }
            committer.start()
            val response = decide(id, "approve", hash, party).extract()
            committer.join(RACE_TIMEOUT_SECONDS * 1_000)
            assertThat(suspension.get(RACE_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS).changed).isTrue()
            assertThat(response.statusCode()).isEqualTo(409)
            assertThat(response.path<String>("code")).isEqualTo("CLIENT_SUSPENDED")
            assertThat(rowStatus(id)).isEqualTo("PENDING")
        } finally {
            holder.close()
            jdbc().use { c ->
                c.prepareStatement("UPDATE mcp_client_suspensions SET state = 'ACTIVE' WHERE client_id = ?").use {
                    it.setString(1, CLIENT)
                    it.executeUpdate()
                }
            }
        }
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `kill switch - a suspended client's proposal is not approvable until lifted`() {
        val id = seedProposal()
        val hash = hashOf(id)
        fun setSuspension(state: String) = jdbc().use { c ->
            c.prepareStatement(
                "INSERT INTO mcp_client_suspensions " +
                    "(client_id, state, revision, changed_by, reason_code, changed_at) " +
                    "VALUES (?, ?, 1, 'it', 'SUSPECTED_ABUSE', now()) " +
                    "ON CONFLICT (client_id) DO UPDATE SET state = EXCLUDED.state, " +
                    "revision = mcp_client_suspensions.revision + 1",
            ).use { s ->
                s.setString(1, CLIENT)
                s.setString(2, state)
                s.executeUpdate()
            }
        }
        setSuspension("SUSPENDED")
        try {
            decide(id, "approve", hash, party).statusCode(409).body("code", equalTo("CLIENT_SUSPENDED"))
            assertThat(rowStatus(id)).isEqualTo("PENDING")
        } finally {
            setSuspension("ACTIVE")
        }
        decide(id, "approve", hash, party).statusCode(200).body("status", equalTo("APPROVED"))
        // The retry of an APPROVED proposal (the step before a payment is initiated) is gated too.
        setSuspension("SUSPENDED")
        try {
            decide(id, "approve", hash, party).statusCode(409).body("code", equalTo("CLIENT_SUSPENDED"))
            assertThat(rowStatus(id)).isEqualTo("APPROVED")
        } finally {
            setSuspension("ACTIVE")
        }
        decide(id, "approve", hash, party).statusCode(200).body("status", equalTo("APPROVED"))
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `approve once with the exact hash, retry idempotent, approval after execution refused`() {
        val id = seedProposal()
        val hash = hashOf(id)
        val before = count("approved")
        given().header(HDR, party).get("/api/v1/payment-proposals?partyId=$party").then().statusCode(200)
            .body("[0].payloadSha256", equalTo(hash))
            .body("[0].approvalRequestId", equalTo("mcp-proposal:$id"))
        decide(id, "approve", hash, party).statusCode(200).body("status", equalTo("APPROVED"))
        // A retry before execution is idempotent: no new state and no second Approved event.
        decide(id, "approve", hash, party).statusCode(200).body("status", equalTo("APPROVED"))
        decide(id, "execution", "0".repeat(64), party, UUID.randomUUID()).statusCode(409)
        decide(id, "execution", hash, party, UUID.randomUUID()).statusCode(200).body("status", equalTo("EXECUTED"))
        decide(id, "approve", hash, party).statusCode(409) // a second approval after success is refused
        assertThat(count("approved")).isEqualTo(before + 1)
        assertThat(outboxCount(id, "PaymentProposalApproved")).isEqualTo(1)
        assertThat(outboxCount(id, "PaymentProposalExecuted")).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `customer rejection uses creation taint and counts only after commit`() {
        val id = seedProposal(synthetic = true)
        val before = count("rejected", synthetic = true)
        jdbc().use { c ->
            c.createStatement().use { sql ->
                // This per-fixture deferred trigger fails at commit after the row and event were written.
                sql.execute(
                    "CREATE FUNCTION fail_proposal_metric_it() RETURNS trigger LANGUAGE plpgsql " +
                        "AS 'BEGIN RAISE EXCEPTION ''forced test rollback''; END'",
                )
                try {
                    sql.execute(
                        "CREATE CONSTRAINT TRIGGER fail_proposal_metric_it AFTER INSERT ON delegation_outbox " +
                            "DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.aggregate_id = '$id') " +
                            "EXECUTE FUNCTION fail_proposal_metric_it()",
                    )
                    decide(id, "reject", "", party).statusCode(500)
                    assertThat(count("rejected", synthetic = true)).isEqualTo(before)
                    assertThat(rowStatus(id)).isEqualTo("PENDING")
                } finally {
                    sql.execute("DROP FUNCTION fail_proposal_metric_it() CASCADE")
                }
            }
        }
        decide(id, "reject", "", party).statusCode(200)
        decide(id, "reject", "", party).statusCode(409)
        assertThat(count("rejected", synthetic = true)).isEqualTo(before + 1)
        assertThat(outboxCount(id, "PaymentProposalRejected", synthetic = true)).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `approval with a mismatched hash is refused and leaves the proposal PENDING`() {
        val id = seedProposal()
        decide(id, "approve", "a".repeat(64), party).statusCode(409).body("code", equalTo("PROPOSAL_HASH_MISMATCH"))
        assertThat(rowStatus(id)).isEqualTo("PENDING")
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `an expired proposal is refused`() {
        val id = seedProposal(createdAt = Instant.now().minus(25, ChronoUnit.HOURS))
        decide(id, "approve", hashOf(id), party).statusCode(409)
        assertThat(rowStatus(id)).isEqualTo("PENDING") // reads as EXPIRED; nothing was approved
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `another party's proposal is invisible and cannot be decided`() {
        val id = seedProposal()
        val other = UUID.randomUUID()
        given().header(HDR, other).get("/api/v1/payment-proposals/$id?partyId=$other").then().statusCode(404)
        decide(id, "approve", hashOf(id), other).statusCode(404)
        // and the party header must match the claimed party
        given().header(HDR, other).get("/api/v1/payment-proposals/$id?partyId=$party").then().statusCode(403)
        assertThat(rowStatus(id)).isEqualTo("PENDING")
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `own-account draft reads both accounts and requires the frozen hash`() {
        val grant = seedGrant()
        val id = UUID.randomUUID()
        val destination = UUID.randomUUID()
        val payload = OwnAccountTransferProposalPayload(account, destination, BigDecimal("250.00"), "CZK")
        val hash = payload.canonicalSha256(id, party)
        jdbc().use { connection ->
            connection.prepareStatement(
                """
                insert into delegation_payment_proposals
                    (id, party_id, grant_id, mcp_client_id, operation_type, debtor_account_id, destination_account_id,
                     amount, currency, payload_sha256, status, created_at, expires_at)
                values (?, ?, ?, ?, 'OWN_ACCOUNT_TRANSFER', ?, ?, 250.00, 'CZK', ?, 'PENDING',
                        now(), now() + interval '1 hour')
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setObject(2, party)
                statement.setObject(3, grant)
                statement.setString(4, CLIENT)
                statement.setObject(5, account)
                statement.setObject(6, destination)
                statement.setString(7, hash)
                assertThat(statement.executeUpdate()).isEqualTo(1)
            }
            assertThatThrownBy {
                connection.createStatement().use {
                    it.executeUpdate(
                        "update delegation_payment_proposals set destination_account_id = '$account' where id = '$id'",
                    )
                }
            }.isInstanceOf(SQLException::class.java).hasMessageContaining("is immutable")
        }

        given().header(HDR, party).get("/api/v1/payment-proposals/$id?partyId=$party").then().statusCode(404)
        given().header(HDR, party).get("/api/v1/payment-proposals/native/$id?partyId=$party").then().statusCode(200)
            .body("destinationAccountId", equalTo(destination.toString()))
            .body("payloadSha256", equalTo(hash))
        decide(id, "approve", "0".repeat(64), party, native = true).statusCode(409)
        assertThat(rowStatus(id)).isEqualTo("PENDING")
        decide(id, "approve", hash, party, native = true).statusCode(200)
        assertThat(rowStatus(id)).isEqualTo("APPROVED")
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = SUB,
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `a proposal whose grant was revoked is rejected, not approvable`() {
        val before = count("rejected")
        val id = seedProposal()
        jdbc().use {
            it.createStatement().executeUpdate(
                "update delegation_grants set status = 'REVOKED' where grantor_party_id = '$party'",
            )
        }
        decide(id, "approve", hashOf(id), party).statusCode(409)
        assertThat(rowStatus(id)).isEqualTo("REJECTED")
        assertThat(outboxCount(id, "PaymentProposalRejected")).isEqualTo(1)
        assertThat(count("rejected")).isEqualTo(before)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `a retry is refused once the grant is no longer active`() {
        val id = seedProposal()
        decide(id, "approve", hashOf(id), party).statusCode(200)
        jdbc().use {
            it.createStatement().executeUpdate(
                "update delegation_grants set status = 'REVOKED' where grantor_party_id = '$party'",
            )
        }
        decide(id, "approve", hashOf(id), party).statusCode(409)
    }

    @Test
    fun `the proposal table refuses TRUNCATE and DELETE`() {
        seedProposal()
        jdbc().use { c ->
            org.assertj.core.api.Assertions.assertThatThrownBy {
                c.createStatement().execute("truncate delegation_payment_proposals")
            }.hasMessageContaining("append-only")
            org.assertj.core.api.Assertions.assertThatThrownBy {
                c.createStatement().execute("delete from delegation_payment_proposals where party_id = '$party'")
            }.hasMessageContaining("append-only")
        }
    }

    // ---- the grant's own write path ----

    @Inject
    lateinit var grants: com.openbank.delegation.infrastructure.persistence.repository.DelegationRepositoryImpl

    @Inject
    lateinit var proposalRepository: PaymentProposalRepository

    @Inject
    lateinit var proposalService: PaymentProposalService

    private fun <T> onEventLoop(block: suspend () -> T): T = io.quarkus.vertx.VertxContextSupport.subscribeAndAwait {
        io.smallrye.mutiny.coroutines.uni(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        ) {
            block()
        }
    }

    /** Any event: this drives the repository's revoke write, not the service's event builder. */
    private class TestGrantEvent(override val aggregateId: UUID) :
        com.openbank.libs.domain.event.DomainEvent(Instant.now()) {
        override val aggregateType = "DelegationGrant"
        override val eventType = "TestGrantClosed"
        override val version = 1L
    }

    @Test
    fun `revoking the grant rejects its pending proposals in the same write, even a malformed row`() {
        val good = seedProposal()
        val grant = grantOf(good)
        val malformed = seedProposal(grant = grant, hashOverride = "0".repeat(64)) // fails domain load
        val revoked = onEventLoop { grants.findById(grant) }!!
            .revoke(party, "customer disconnected the client", java.time.OffsetDateTime.now())
        onEventLoop { grants.save(revoked, TestGrantEvent(grant)) }
        assertThat(rowStatus(good)).isEqualTo("REJECTED")
        assertThat(rowStatus(malformed)).isEqualTo("REJECTED")
        assertThat(outboxCount(malformed, "PaymentProposalRejected")).isEqualTo(1)
        assertThat(grantStatus(grant)).isEqualTo("REVOKED")
    }

    private fun grantOf(proposal: UUID): UUID = jdbc().use { c ->
        c.createStatement().executeQuery("select grant_id from delegation_payment_proposals where id = '$proposal'")
            .use {
                it.next()
                UUID.fromString(it.getString(1))
            }
    }

    private fun grantStatus(grant: UUID): String = jdbc().use { c ->
        c.createStatement().executeQuery("select status from delegation_grants where id = '$grant'")
            .use {
                it.next()
                it.getString(1)
            }
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `V2 create and cached receipt require the exact live connection and current ownership`() {
        val ownership = mockk<RestResourceOwnershipClient>()
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account) } returns
            OwnershipVerdict.OWNED
        QuarkusMock.installMockForType(ownership, RestResourceOwnershipClient::class.java)
        val connection = seedConnection()
        val targetGrant = seedGrant(connection)
        seedSelectedOrigin(connection, targetGrant, false)
        val created = count("created")
        val otherConnection = seedConnection()
        val key = UUID.randomUUID().toString()

        create(key = key).statusCode(403)
        seedGrant()
        create(key = key, connectionId = otherConnection).statusCode(403)
        val result = create(key = key, connectionId = connection, synthetic = true).statusCode(201)
        val id = result.body("status", equalTo("PENDING")).extract().path<String>("proposalId")
        assertThat(count("created")).isEqualTo(created + 1)
        assertThat(outboxCount(UUID.fromString(id), "PaymentProposalCreated", synthetic = false)).isEqualTo(1)
        assertThat(grantOf(UUID.fromString(id))).isEqualTo(targetGrant)
        create(key = key, connectionId = connection).statusCode(201).header("X-Idempotency-Replayed", equalTo("true"))
        coEvery {
            ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account)
        } returns OwnershipVerdict.NOT_OWNED
        create(key = key, connectionId = connection).statusCode(403)
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account) } returns
            OwnershipVerdict.OWNED
        jdbc().use {
            it.createStatement().executeUpdate(
                "update delegation_grants set status = 'REVOKED' where id = '$targetGrant'",
            )
        }
        create(key = key, connectionId = connection).statusCode(403)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `V2 revoke closes only its pending proposal and writes one lifecycle event`() {
        val connection = seedConnection()
        val grant = seedGrant(connection)
        val target = seedProposal(grant = grant)
        val other = seedProposal(grant = seedGrant(seedConnection()))
        val path = "/api/v1/delegations/mcp-connect/customer/connections/$connection/revoke"
        fun revoke(asParty: UUID) = given().contentType(ContentType.JSON).header(HDR, asParty)
            .header("Idempotency-Key", connection.toString())
            .body("{}").post(path).then()
        revoke(UUID.randomUUID()).statusCode(404)
        revoke(party).statusCode(204)
        revoke(party).statusCode(204)
        assertThat(grantStatus(grant)).isEqualTo("REVOKED")
        assertThat(rowStatus(target)).isEqualTo("REJECTED")
        assertThat(rowStatus(other)).isEqualTo("PENDING")
        assertThat(outboxCount(target, "PaymentProposalRejected")).isEqualTo(1)
    }

    // ---- helpers ----

    private fun create(
        client: String = CLIENT,
        jkt: String = JKT,
        debtor: UUID = account,
        name: String = "Elektrárna Praha a.s.",
        key: String = UUID.randomUUID().toString(),
        connectionId: UUID? = null,
        synthetic: Boolean = false,
    ) = given().contentType(ContentType.JSON).header("X-OpenBank-Synthetic", synthetic).body(
        mapOf(
            "partyId" to party.toString(), "mcpClientId" to client, "keyThumbprint" to jkt,
            "operationType" to "DOMESTIC_PAYMENT", "debtorAccountId" to debtor.toString(),
            "creditorIban" to IBAN, "creditorName" to name, "amount" to "1250.50", "currency" to "CZK",
        ) + (connectionId?.let { mapOf("connectionId" to it.toString()) } ?: emptyMap()),
    ).header("Idempotency-Key", key).post("/api/v1/payment-proposals").then()

    private fun createHosted(connection: UUID?, key: String, debtor: UUID = account, destination: UUID? = null) =
        given().contentType(ContentType.JSON).body(
            mapOf(
                "partyId" to party.toString(),
                "mcpClientId" to CLIENT,
                "operationType" to (if (destination == null) "DOMESTIC_PAYMENT" else "OWN_ACCOUNT_TRANSFER"),
                "debtorAccountId" to debtor.toString(),
                "amount" to "1250.50",
                "currency" to "CZK",
            ) + (
                if (destination == null) {
                    mapOf("creditorIban" to IBAN, "creditorName" to "Synthetic beneficiary")
                } else {
                    mapOf("destinationAccountId" to destination.toString())
                }
                ) + (connection?.let { mapOf("connectionId" to it.toString()) } ?: emptyMap()),
        ).header("Idempotency-Key", key).post("/api/v1/payment-proposals/hosted").then()

    private fun hostedStatus(id: UUID, connection: UUID, asParty: UUID = party, client: String = CLIENT) =
        given().queryParam("partyId", asParty).queryParam("mcpClientId", client).queryParam("connectionId", connection)
            .get("/api/v1/payment-proposals/hosted/$id/status").then()

    private fun decide(
        id: UUID,
        verb: String,
        hash: String,
        asParty: UUID,
        paymentId: UUID? = null,
        native: Boolean = false,
    ) = given().contentType(ContentType.JSON)
        .header(HDR, asParty)
        .header("Idempotency-Key", UUID.randomUUID().toString())
        .body(
            mapOf("partyId" to asParty.toString(), "payloadSha256" to hash) +
                (paymentId?.let { mapOf("paymentId" to it.toString()) } ?: emptyMap()),
        )
        .post("/api/v1/payment-proposals/${if (native) "native/" else ""}$id/$verb").then()

    private fun payload() = PaymentProposalPayload(
        PaymentProposalOperationType.DOMESTIC_PAYMENT,
        account,
        IBAN,
        "Elektrárna Praha a.s.",
        BigDecimal("1250.50"),
        "CZK",
    )

    private fun hashOf(id: UUID) = PaymentProposal.canonicalSha256(id, party, payload())

    private fun upsertClientSuspension(state: String) = jdbc().use { c ->
        c.prepareStatement(
            "INSERT INTO mcp_client_suspensions (client_id, state, revision, changed_by, reason_code, changed_at) " +
                "VALUES (?, ?, 1, 'it', 'SUSPECTED_ABUSE', now()) " +
                "ON CONFLICT (client_id) DO UPDATE SET state = EXCLUDED.state, " +
                "revision = mcp_client_suspensions.revision + 1",
        ).use {
            it.setString(1, CLIENT)
            it.setString(2, state)
            it.executeUpdate()
        }
    }

    /** Waits until [count] transactions are queued on the test client's advisory lock. */
    private fun awaitLockWaiters(count: Int) {
        val deadline = System.nanoTime() + RACE_TIMEOUT_SECONDS * 1_000_000_000L
        while (lockWaiters() < count) {
            check(System.nanoTime() < deadline) { "fewer than $count waiters queued on the client lock" }
            Thread.sleep(RACE_POLL_MILLIS)
        }
    }

    private fun lockWaiters(): Int = jdbc().use { c ->
        // Closing the connection closes the statement and result set.
        val query = c.prepareStatement(
            "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted " +
                "AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)",
        )
        query.setString(1, "mcp-client:$CLIENT")
        val rows = query.executeQuery()
        rows.next()
        rows.getInt(1)
    }

    private fun jdbc(): Connection = DriverManager.getConnection(
        ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
        "openbank",
        "openbank_secret",
    )

    private fun seedGrant(
        connectionId: UUID? = null,
        thumbprint: String? = JKT,
        capability: String = "ACCOUNT_PROPOSE_PAYMENT",
    ): UUID {
        val id = UUID.randomUUID()
        val sqlThumbprint = thumbprint?.let { "'$it'" } ?: "NULL"
        val sqlConnection = connectionId?.let { "'$it'" } ?: "NULL"
        jdbc().use { c ->
            c.createStatement().executeUpdate(
                """
                insert into delegation_grants
                    (id, grantor_party_id, grantee_party_id, resource_type, resource_id, valid_from, status,
                     grantee_type, grantee_client_id, grantee_key_thumbprint, mcp_connection_id)
                values ('$id', '$party', '${DelegationGrant.mcpClientGranteeId(
                    CLIENT,
                )}', 'ACCOUNT', '$account', now() - interval '1 day', 'ACTIVE',
                        'MCP_CLIENT', '$CLIENT', $sqlThumbprint, $sqlConnection)
                """.trimIndent(),
            )
            c.createStatement().executeUpdate(
                "insert into delegation_capabilities (grant_id, capability) values ('$id', '$capability')",
            )
        }
        return id
    }

    private fun seedConnection(thumbprint: String? = JKT, proposalScope: Boolean = false): UUID {
        val connection = UUID.randomUUID()
        val sqlThumbprint = thumbprint?.let { "'$it'" } ?: "NULL"
        val sqlScopes = if (proposalScope) "array['openid','mcp:payment:propose']" else "array['openid']"
        fun reference() = UUID.randomUUID().toString().replace("-", "").repeat(2)
        jdbc().use { c ->
            c.createStatement().executeUpdate(
                """
                insert into mcp_connect_requests
                    (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at,
                     challenge_id, context_sha256, code_binding_ref, staged_at, refresh_family_ref,
                     connection_id, activated_at, grant_valid_until)
                values ('${reference()}', '$party', '$CLIENT', $sqlThumbprint, '127.0.0.1', 'https://mcp.test/customer/mcp',
                        $sqlScopes, now() + interval '1 minute', '${UUID.randomUUID()}', '${reference()}',
                        '${reference()}', now() - interval '1 minute', '${reference()}', '$connection',
                        now() - interval '30 seconds', now() + interval '1 day')
                """.trimIndent(),
            )
        }
        return connection
    }

    private fun seedSelectedOrigin(connection: UUID, grant: UUID, synthetic: Boolean) {
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into mcp_connect_selected_accounts (request_ref, account_id, grant_id, capabilities, synthetic)
                select request_ref, ?, ?, ARRAY['ACCOUNT_PROPOSE_PAYMENT'], ? from mcp_connect_requests
                where connection_id = ?
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, account)
                s.setObject(2, grant)
                s.setBoolean(3, synthetic)
                s.setObject(4, connection)
                assertThat(s.executeUpdate()).isEqualTo(1)
            }
        }
    }

    private fun seedProposal(
        createdAt: Instant = Instant.now(),
        grant: UUID = seedGrant(),
        hashOverride: String? = null,
        synthetic: Boolean = false,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into delegation_payment_proposals
                    (id, party_id, grant_id, mcp_client_id, operation_type, debtor_account_id, creditor_iban,
                     creditor_name, amount, currency, payload_sha256, status, created_at, expires_at, synthetic)
                values (?, ?, ?, ?, 'DOMESTIC_PAYMENT', ?, ?, ?, 1250.50, 'CZK', ?, 'PENDING', ?, ?, ?)
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, id)
                s.setObject(2, party)
                s.setObject(3, grant)
                s.setString(4, CLIENT)
                s.setObject(5, account)
                s.setString(6, IBAN)
                s.setString(7, "Elektrárna Praha a.s.")
                s.setString(8, hashOverride ?: hashOf(id))
                s.setTimestamp(9, Timestamp.from(createdAt))
                s.setTimestamp(10, Timestamp.from(createdAt.plus(24, ChronoUnit.HOURS)))
                s.setBoolean(11, synthetic)
                s.executeUpdate()
            }
        }
        return id
    }

    private fun proposalCount(): Int = jdbc().use { c ->
        c.createStatement().executeQuery("select count(*) from delegation_payment_proposals where party_id = '$party'")
            .use {
                it.next()
                it.getInt(1)
            }
    }

    private fun rowStatus(id: UUID): String = jdbc().use { c ->
        c.createStatement().executeQuery("select status from delegation_payment_proposals where id = '$id'").use {
            it.next()
            it.getString(1)
        }
    }

    private fun outboxCount(id: UUID, type: String, synthetic: Boolean? = null): Int = jdbc().use { c ->
        c.createStatement().executeQuery(
            "select count(*) from delegation_outbox where aggregate_id = '$id' and event_type = '$type'" +
                (synthetic?.let { " and synthetic = $it" } ?: ""),
        ).use {
            it.next()
            it.getInt(1)
        }
    }

    private companion object {
        const val RACE_POLL_MILLIS = 20L
        const val RACE_TIMEOUT_SECONDS = 30L
        const val MCP = "service-account-openbank-mcp"
        const val EDGE = "service-account-openbank-edge"
        const val SUB = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"
        const val HDR = "X-Customer-Party-Id"
        const val CLIENT = "mcp-hosted-reference"
        const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
        const val IBAN = "CZ6508000000192000145399"
    }
}

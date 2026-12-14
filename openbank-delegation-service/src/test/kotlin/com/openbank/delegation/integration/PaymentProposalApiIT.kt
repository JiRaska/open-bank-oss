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
import com.openbank.delegation.domain.model.ProposalActor
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.delegation.infrastructure.client.FraudProposalAssessmentAdapter
import com.openbank.delegation.infrastructure.client.RestResourceOwnershipClient
import com.openbank.delegation.it.PostgresTestResource
import com.openbank.libs.fincrime.FraudVerdict
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import io.micrometer.core.instrument.MeterRegistry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.runtime.StartupEvent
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
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.future.await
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
import java.util.concurrent.Callable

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
            // The scheduled receipt signer would race the tests that sign or back off by hand.
            "openbank.delegation.receipt.signing-enabled" to "false",
            // Shared with McpConnectionActivityIT and the MCP connection pact replay (#16650): one
            // profile, one Quarkus boot, instead of a near-identical second profile.
            "openbank.delegation.mcp-client-display-names" to "mcp-hosted-reference=Reference Assistant",
        )
    }

    class InMemoryKafka : io.quarkus.test.common.QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            io.smallrye.reactive.messaging.memory.InMemoryConnector.switchOutgoingChannelsToInMemory(
                "delegation-events-out",
                "payment-proposal-events-out",
                "delegation-audit-out",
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
    fun `a create that expires stale rows never deadlocks with a revoke of their grant`() {
        // #18009 review: create (expire stale rows, then insert) and a grant revoke (reject that
        // grant's pending rows) touch the same rows and both append to the audit chain. With rows
        // locked in id order and the chain head last, neither can wait on the other in a cycle:
        // no 40P01 (a 500 here), and the revoke always lands.
        repeat(DEADLOCK_ROUNDS) {
            val revokedGrant = seedGrant()
            val staleAt = Instant.now().minus(25, ChronoUnit.HOURS)
            repeat(STALE_ROWS) { seedProposal(createdAt = staleAt, grant = revokedGrant) }
            repeat(2) { seedProposal(grant = revokedGrant) }
            seedGrant() // a second active grant, so the create can still proceed after the revoke
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val revoke = pool.submit {
                    val revoked = onEventLoop { grants.findById(revokedGrant) }!!
                        .revoke(party, "deadlock probe", java.time.OffsetDateTime.now())
                    onEventLoop { grants.save(revoked, TestGrantEvent(revokedGrant)) }
                }
                val createStatus = pool.submit<Int> { create().extract().statusCode() }
                // A deadlock victim throws here.
                revoke.get(CONTENTION_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
                assertThat(createStatus.get(CONTENTION_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS))
                    .describedAs("create must not fail as a deadlock victim").isLessThan(SERVER_ERROR)
            } finally {
                pool.shutdownNow()
            }
            assertThat(grantStatus(revokedGrant)).isEqualTo("REVOKED")
        }
        assertThat(com.openbank.libs.audit.AuditChain.verify(auditEnvelopes()).intact).isTrue()
    }

    @Test
    fun `a connection revoke over several grants never deadlocks with a create expiring their rows`() {
        // #18009 re-review: a connection revoke rejects the pending rows of EVERY grant bound to the
        // connection in one transaction. Looping per grant locked grant 2's rows while already
        // holding the chain head from grant 1, against a create that locks all stale rows (across
        // both grants, in id order) and then waits for the head: a cycle. One set-based lock over
        // all the grants' rows, taken before the first head write, cannot form one.
        repeat(DEADLOCK_ROUNDS) {
            val connection = seedConnection()
            val connected = List(CONNECTION_GRANTS) { seedGrant(connectionId = connection) }
            val staleAt = Instant.now().minus(25, ChronoUnit.HOURS)
            connected.forEach { grant ->
                repeat(STALE_ROWS) { seedProposal(createdAt = staleAt, grant = grant) }
                repeat(2) { seedProposal(grant = grant) }
            }
            seedGrant() // an unconnected active grant, so the create can still proceed
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val revoke = pool.submit<Boolean> { onEventLoop { connectStore.revoke(party, connection) } }
                val createStatus = pool.submit<Int> { create().extract().statusCode() }
                // A deadlock victim throws here.
                assertThat(revoke.get(CONTENTION_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)).isTrue()
                assertThat(createStatus.get(CONTENTION_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS))
                    .describedAs("create must not fail as a deadlock victim").isLessThan(SERVER_ERROR)
            } finally {
                pool.shutdownNow()
            }
            connected.forEach { grant -> assertThat(grantStatus(grant)).isEqualTo("REVOKED") }
        }
        assertThat(com.openbank.libs.audit.AuditChain.verify(auditEnvelopes()).intact).isTrue()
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
        val createFrom = Instant.now()
        val first = create(synthetic = true).statusCode(201).body("status", equalTo("PENDING"))
            .extract().path<String>("proposalId")
        val createTo = Instant.now()
        create(synthetic = true).statusCode(200).body("deduplicated", equalTo(true)).body("proposalId", equalTo(first))
        assertThat(unknown("created")).isEqualTo(created + 1)
        assertThat(unknown("deduplicated")).isEqualTo(duplicate + 1)
        assertThat(count("created", synthetic = true)).isEqualTo(provenSynthetic)
        assertThat(count("expired", synthetic = true)).isEqualTo(expired + 1)
        assertThat(outboxCount(UUID.fromString(first), "PaymentProposalCreated", synthetic = false)).isEqualTo(1)
        assertThat(rowStatus(UUID.fromString(first))).isEqualTo("PENDING")
        assertThat(outboxCount(UUID.fromString(first), "PaymentProposalCreated")).isEqualTo(1)
        // Created by the MCP client, never attributed to the customer or the bank.
        assertActor(UUID.fromString(first), "payment-proposal.created", "AI_AGENT", CLIENT)
        assertOccurredBetween(UUID.fromString(first), "payment-proposal.created", createFrom, createTo)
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

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `combined DPoP create and status use the exact connection grant and key`() {
        val ownership = mockk<RestResourceOwnershipClient>()
        coEvery { ownership.verifyOwnership(party, DelegationResourceType.ACCOUNT, account) } returns
            OwnershipVerdict.OWNED
        QuarkusMock.installMockForType(ownership, RestResourceOwnershipClient::class.java)
        val connection = seedConnection(thumbprint = JKT, proposalScope = true)
        val grant = seedGrant(connection)
        seedSelectedOrigin(connection, grant, false)
        val id = create(connectionId = connection).statusCode(201).body("status", equalTo("PENDING"))
            .extract().path<String>("proposalId")
        val proposalId = UUID.fromString(id)
        assertThat(grantOf(proposalId)).isEqualTo(grant)

        hostedStatus(proposalId, connection, keyThumbprint = JKT).statusCode(200)
            .body("proposalId", equalTo(id)).body("status", equalTo("PENDING"))
        val missing = hostedStatus(UUID.randomUUID(), connection, keyThumbprint = JKT)
            .statusCode(404).extract().asString()
        assertThat(hostedStatus(proposalId, connection).statusCode(404).extract().asString()).isEqualTo(missing)
        assertThat(
            hostedStatus(proposalId, connection, keyThumbprint = "A".repeat(43))
                .statusCode(404).extract().asString(),
        ).isEqualTo(missing)
        hostedStatus(proposalId, connection, keyThumbprint = "not-a-jkt").statusCode(400)
        val otherConnection = seedConnection(thumbprint = JKT, proposalScope = true)
        seedGrant(otherConnection)
        assertThat(
            hostedStatus(proposalId, otherConnection, keyThumbprint = JKT).statusCode(404).extract().asString(),
        ).isEqualTo(missing)
        hostedStatus(proposalId, connection, asParty = UUID.randomUUID(), keyThumbprint = JKT).statusCode(404)
        hostedStatus(proposalId, connection, client = "unrelated", keyThumbprint = JKT).statusCode(404)

        create(connectionId = connection, debtor = UUID.randomUUID()).statusCode(403)
        val readOnlyConnection = seedConnection(thumbprint = JKT, proposalScope = true)
        seedGrant(readOnlyConnection, capability = "ACCOUNT_READ_BALANCES")
        create(connectionId = readOnlyConnection).statusCode(403)
        decide(proposalId, "approve", hashOf(proposalId), party).statusCode(403)
        decide(proposalId, "execution", hashOf(proposalId), party, UUID.randomUUID()).statusCode(403)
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
    fun `a signature that does not verify under the published key is never stored`() {
        val id = seedProposal()
        decide(id, "approve", hashOf(id), party).statusCode(200)
        val signing = receiptSigning
        val wrongKey = object : com.openbank.delegation.application.port.out.ReceiptSigner {
            private val real = receiptSigner
            private val other = com.openbank.delegation.infrastructure.receipt.LocalReceiptSigner()
            override val kid: String get() = real.kid
            override fun signDer(input: ByteArray): ByteArray = other.signDer(input) // a different key
            override fun publicKeyDer(): ByteArray = real.publicKeyDer()
        }
        val mismatched = com.openbank.delegation.infrastructure.receipt.ReceiptSigningService(
            wrongKey,
            lifecycleOutbox,
            com.fasterxml.jackson.databind.ObjectMapper(),
            com.openbank.delegation.infrastructure.receipt.ReceiptFormat.V1,
        )
        org.assertj.core.api.Assertions.assertThatThrownBy { onEventLoop { mismatched.sign(id) } }
            .hasMessageStartingWith("signature_mismatch")
        assertThat(receiptColumn(id, "status")).isEqualTo("PENDING")
        assertThat(outboxCount(id, "PaymentProposalReceiptSigned")).isZero()
        assertThat(onEventLoop { signing.sign(id) }).isTrue() // the right key still signs it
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
    fun `format v2 stores the ML-DSA-87 half next to the ES256 signature over the same signed body`() {
        val id = seedProposal()
        decide(id, "approve", hashOf(id), party).statusCode(200)
        val v2 = com.openbank.delegation.infrastructure.receipt.ReceiptSigningService(
            receiptSigner,
            lifecycleOutbox,
            com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules(),
            com.openbank.delegation.infrastructure.receipt.ReceiptFormat(
                com.openbank.delegation.infrastructure.receipt.LocalMlDsaReceiptSigner(),
            ),
        )
        assertThat(onEventLoop { v2.sign(id) }).isTrue()
        assertThat(receiptColumn(id, "status")).isEqualTo("SIGNED")
        assertThat(receiptColumn(id, "signed_body")).contains("\"mlDsaAlg\":\"ML-DSA-87\"").contains("\"v\":2")
        assertThat(java.util.Base64.getUrlDecoder().decode(receiptColumn(id, "ml_dsa_signature"))).hasSize(4627)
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
    fun `a receipt row for a proposal that was never approved is never signed`() {
        val id = seedProposal() // PENDING, never approved
        jdbc().use { c ->
            c.createStatement().execute(
                "insert into delegation_approval_receipts (proposal_id, receipt_id, payload_sha256, mcp_client_id, " +
                    "grant_id, approved_at, audit_producer, audit_seq, audit_hash) values ('$id', " +
                    "'${UUID.randomUUID()}', '${"a".repeat(64)}', 'x', '${grantOf(id)}', now(), " +
                    "'delegation-service', 1, '${"b".repeat(64)}')",
            )
        }
        assertThat(onEventLoop { receiptSigning.sign(id) }).isFalse()
        assertThat(receiptColumn(id, "status")).isEqualTo("PENDING")
    }

    @Test
    fun `a disabled signer reports no liveness series, so it can never look stale`() {
        // This profile sets openbank.delegation.receipt.signing-enabled=false.
        val metric = com.openbank.libs.observability.WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SECONDS
        val gauge = meters.find(metric).tag("workflow", "delegation-receipt-signer").gauge()
        assertThat(gauge).isNull()
    }

    @Inject
    lateinit var lifecycleOutbox: com.openbank.delegation.application.port.out.DelegationOutboxRepository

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
    fun `two concurrent signers produce exactly one signature and one event`() {
        val id = seedProposal()
        decide(id, "approve", hashOf(id), party).statusCode(200)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val results = try {
            List(2) { pool.submit<Boolean> { onEventLoop { receiptSigning.sign(id) } } }
                .map { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertThat(results.count { it }).isEqualTo(1)
        assertThat(receiptColumn(id, "status")).isEqualTo("SIGNED")
        assertThat(outboxCount(id, "PaymentProposalReceiptSigned")).isEqualTo(1)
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
    fun `a failing receipt backs off on its own row and never blocks another`() {
        // Only this test's receipts may be due, so all are in the job's first lease batch.
        // Receipts refuse DELETE, so earlier tests' rows are parked out of the lease window instead.
        parkPendingReceipts()
        val bad = seedProposal()
        decide(bad, "approve", hashOf(bad), party).statusCode(200)
        val good = seedProposal()
        decide(good, "approve", hashOf(good), party).statusCode(200)
        val stale = seedProposal()
        decide(stale, "approve", hashOf(stale), party).statusCode(200)
        val obsolete = seedProposal()
        decide(obsolete, "approve", hashOf(obsolete), party).statusCode(200)
        val replacement = UUID.randomUUID()
        val signing =
            io.mockk.mockk<com.openbank.delegation.infrastructure.receipt.ReceiptSigningService>(relaxed = true)
        io.mockk.coEvery { signing.sign(bad, any()) } throws
            com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException("signer_unavailable: test")
        io.mockk.coEvery { signing.sign(good, any()) } returns true
        io.mockk.coEvery { signing.sign(obsolete, any()) } returns false
        io.mockk.coEvery { signing.sign(stale, any()) } coAnswers {
            // The JDBC change runs on a worker; failure handling resumes on the original Vert.x context.
            Vertx.currentContext().executeBlocking(
                Callable {
                    jdbc().use { c ->
                        c.prepareStatement(
                            "UPDATE delegation_approval_receipts SET lease_owner = ? WHERE proposal_id = ?",
                        ).use { statement ->
                            statement.setObject(1, replacement)
                            statement.setObject(2, stale)
                            statement.executeUpdate()
                        }
                    }
                },
                false,
            ).toCompletionStage().await()
            throw com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException(
                "signer_unavailable: test",
            )
        }
        val job = com.openbank.delegation.infrastructure.receipt.ReceiptSigningJob(signing, true)

        val liveness = mockk<WorkflowLivenessRecorder>(relaxed = true)
        job.domainMetrics = mockk<DomainMetrics> {
            every { registerWorkflowLiveness(any(), any()) } returns liveness
        }
        job.registerLiveness(StartupEvent())

        onEventLoop { job.signDue() }

        verify(exactly = 1) { liveness.recordRun(succeeded = 1, failedByReason = mapOf("signing" to 2)) }
        io.mockk.coVerify(exactly = 1) { signing.sign(good, any()) }
        io.mockk.coVerify(exactly = 1) { signing.sign(obsolete, any()) }
        assertThat(receiptColumn(bad, "attempt_count")).isEqualTo("1")
        assertThat(receiptColumn(bad, "last_error")).isEqualTo("signer_unavailable")
        assertThat(receiptColumn(bad, "lease_owner")).isNull()
        assertThat(receiptColumn(stale, "lease_owner")).isEqualTo(replacement.toString())
        assertThat(receiptColumn(stale, "attempt_count")).isEqualTo("0")
        assertThat(receiptColumn(stale, "last_error")).isNull()
        assertThat(receiptColumn(bad, "case when next_attempt_at > now() then 'later' end")).isEqualTo("later")

        // Backed off: the next pass does not lease the failed row again.
        onEventLoop { job.signDue() }
        io.mockk.coVerify(exactly = 1) { signing.sign(bad, any()) }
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
    fun `a PENDING receipt can be leased and signed, and a SIGNED receipt can never be changed`() {
        // Only this test's receipt may be due, so the job's lease takes it.
        parkPendingReceipts()
        val id = seedProposal()
        decide(id, "approve", hashOf(id), party).statusCode(200)
        // Evidence is frozen even while the work queue may lease and retry this PENDING row.
        jdbc().use { c ->
            c.prepareStatement(
                "UPDATE delegation_approval_receipts SET audit_seq = audit_seq + 1 WHERE proposal_id = ?",
            ).use { statement ->
                statement.setObject(1, id)
                org.assertj.core.api.Assertions.assertThatThrownBy { statement.executeUpdate() }
                    .hasMessageContaining("approved receipt statement is immutable")
            }
        }
        val job = com.openbank.delegation.infrastructure.receipt.ReceiptSigningJob(receiptSigning, true)
        onEventLoop { job.signDue() }
        assertThat(receiptColumn(id, "status")).isEqualTo("SIGNED")
        val signature = receiptColumn(id, "signature")
        // SIGNED is evidence: no column of it may change, not even the work-queue ones.
        jdbc().use { c ->
            listOf(
                "update delegation_approval_receipts set signature = 'forged' where proposal_id = '$id'",
                "update delegation_approval_receipts set status = 'PENDING', signature = null where proposal_id = '$id'",
                "update delegation_approval_receipts set last_error = 'x' where proposal_id = '$id'",
            ).forEach { sql ->
                org.assertj.core.api.Assertions.assertThatThrownBy { c.createStatement().executeUpdate(sql) }
                    .hasMessageContaining("signed approval receipt is immutable")
            }
        }
        assertThat(receiptColumn(id, "status")).isEqualTo("SIGNED")
        assertThat(receiptColumn(id, "signature")).isEqualTo(signature)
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
    fun `a managed key that cannot be reached leaves the receipt PENDING as signer_unavailable`() {
        // Only this test's receipt may be due, so the job's lease takes it.
        parkPendingReceipts()
        val id = seedProposal()
        decide(id, "approve", hashOf(id), party).statusCode(200)
        // The kid and public key are fetched lazily from the managed key; an SDK failure there is the
        // signer being unavailable, exactly like a failed Sign call.
        val kms = io.mockk.mockk<software.amazon.awssdk.services.kms.KmsClient>()
        io.mockk.every { kms.getPublicKey(any<software.amazon.awssdk.services.kms.model.GetPublicKeyRequest>()) } throws
            software.amazon.awssdk.core.exception.SdkClientException.create("unreachable")
        val unreachable = com.openbank.delegation.infrastructure.receipt.ReceiptSigningService(
            com.openbank.delegation.infrastructure.receipt.KmsReceiptSigner(kms, "alias/test"),
            lifecycleOutbox,
            com.fasterxml.jackson.databind.ObjectMapper(),
            com.openbank.delegation.infrastructure.receipt.ReceiptFormat.V1,
        )
        val job = com.openbank.delegation.infrastructure.receipt.ReceiptSigningJob(unreachable, true)

        onEventLoop { job.signDue() }
        assertThat(receiptColumn(id, "status")).isEqualTo("PENDING")
        assertThat(receiptColumn(id, "last_error")).isEqualTo("signer_unavailable")
        assertThat(receiptColumn(id, "attempt_count")).isEqualTo("1")
        assertThat(outboxCount(id, "PaymentProposalReceiptSigned")).isZero()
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
    fun `with no managed key configured an approval still succeeds and its receipt waits as signer_unconfigured`() {
        // The merged default is signer=none until the managed key is applied. Approval only enqueues
        // the receipt row and never calls the signer, so it must not be blocked by a missing key.
        parkPendingReceipts()
        val id = seedProposal()
        decide(id, "approve", hashOf(id), party).statusCode(200).body("status", equalTo("APPROVED"))
        assertThat(rowStatus(id)).isEqualTo("APPROVED")
        val unconfigured = com.openbank.delegation.infrastructure.receipt.ReceiptSigningService(
            com.openbank.delegation.infrastructure.receipt.UnconfiguredReceiptSigner,
            lifecycleOutbox,
            com.fasterxml.jackson.databind.ObjectMapper(),
            com.openbank.delegation.infrastructure.receipt.ReceiptFormat.V1,
        )
        val job = com.openbank.delegation.infrastructure.receipt.ReceiptSigningJob(unconfigured, true)

        onEventLoop { job.signDue() }
        assertThat(rowStatus(id)).isEqualTo("APPROVED")
        assertThat(receiptColumn(id, "status")).isEqualTo("PENDING")
        assertThat(receiptColumn(id, "last_error")).isEqualTo("signer_unconfigured")
        assertThat(outboxCount(id, "PaymentProposalReceiptSigned")).isZero()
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
    fun `an approval enqueues a PENDING receipt that the relay signs over the approval's own chain position`() {
        val id = seedProposal()
        val hash = hashOf(id)
        decide(id, "approve", hash, party).statusCode(200)
        val approvalRecord = auditEnvelopes().single {
            it["resourceId"] == id.toString() && it["operation"] == "payment-proposal.approved"
        }
        assertThat(receiptColumn(id, "status")).isEqualTo("PENDING")
        assertThat(receiptColumn(id, "audit_seq")).isEqualTo(approvalRecord["seq"].toString())
        assertThat(receiptColumn(id, "audit_hash")).isEqualTo(approvalRecord["hash"])

        assertThat(onEventLoop { receiptSigning.sign(id) }).isTrue()
        assertThat(receiptColumn(id, "status")).isEqualTo("SIGNED")
        val body = receiptColumn(id, "signed_body")!!
        val signature = receiptColumn(id, "signature")!!
        val verifier = java.security.Signature.getInstance("SHA256withECDSA").apply {
            initVerify(
                java.security.KeyFactory.getInstance("EC")
                    .generatePublic(java.security.spec.X509EncodedKeySpec(receiptSigner.publicKeyDer())),
            )
            update("openbank.mcp.proposal.receipt.v1".toByteArray() + byteArrayOf(0) + body.toByteArray())
        }
        assertThat(verifier.verify(com.openbank.delegation.domain.model.ApprovalReceipts.joseToDer(signature))).isTrue()
        assertThat(body).contains("\"payloadSha256\":\"$hash\"").doesNotContain(IBAN)
        assertThat(outboxCount(id, "PaymentProposalReceiptSigned")).isEqualTo(1)
        // A second pass leaves the single committed signature and event intact.
        assertThat(onEventLoop { receiptSigning.sign(id) }).isFalse()
        assertThat(receiptColumn(id, "signature")).isEqualTo(signature)
        assertThat(outboxCount(id, "PaymentProposalReceiptSigned")).isEqualTo(1)
    }

    @Inject
    lateinit var receiptSigning: com.openbank.delegation.infrastructure.receipt.ReceiptSigningService

    @Inject
    lateinit var receiptSigner: com.openbank.delegation.application.port.out.ReceiptSigner

    /** Moves every PENDING receipt out of the lease window: the table refuses DELETE (V62). */
    private fun parkPendingReceipts() = jdbc().use { c ->
        c.createStatement().executeUpdate(
            "update delegation_approval_receipts set next_attempt_at = now() + interval '1 day' " +
                "where status = 'PENDING'",
        )
    }

    private fun receiptColumn(proposal: UUID, column: String): String? = jdbc().use { c ->
        c.createStatement()
            .executeQuery("select $column from delegation_approval_receipts where proposal_id = '$proposal'")
            .use { if (it.next()) it.getString(1)?.trim() else null }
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
    fun `the chain-head lock under contention - concurrent approvals during a bulk revoke`() {
        // #18009 review: every proposal write takes the producer's chain-head lock last in its
        // transaction. Measure what that costs when decisions race a set-based revoke.
        val approvals = List(CONTENDED_WRITES) { seedProposal() }
        val firstRevoked = seedProposal()
        val revokedGrant = grantOf(firstRevoked)
        val revokedRows = listOf(firstRevoked) + List(CONTENDED_WRITES - 1) { seedProposal(grant = revokedGrant) }
        val probe = (approvals + revokedRows).map { it.toString() }.toSet()
        val before = chainHeadSeq()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(CONTENDED_WRITES + 1)
        val (approveMs, revokeMs) = try {
            val revoke = pool.submit<Long> {
                timedMs {
                    val revoked = onEventLoop { grants.findById(revokedGrant) }!!
                        .revoke(party, "contention probe", java.time.OffsetDateTime.now())
                    onEventLoop { grants.save(revoked, TestGrantEvent(revokedGrant)) }
                }
            }
            val decisions = approvals.map { id ->
                pool.submit<Long> { timedMs { decide(id, "approve", hashOf(id), party).statusCode(200) } }
            }
            decisions.map { it.get(CONTENTION_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS) } to
                revoke.get(CONTENTION_TIMEOUT_S, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        val sorted = approveMs.sorted()
        println(
            "AUDIT-HEAD-LOCK writes=${CONTENDED_WRITES * 2} approve_p50_ms=${sorted[sorted.size / 2]} " +
                "approve_max_ms=${sorted.last()} bulk_revoke_ms=$revokeMs",
        )
        // Correctness under contention: one link per change, the head never runs ahead or forks.
        // Counted per probe proposal: the scheduled sweeps of the same JVM may append their own
        // links in this window, so the head delta alone is not this probe's.
        val window = auditEnvelopes().filter { (it["seq"] as Number).toLong() > before }
        window.filter { it["resourceId"] !in probe }.forEach {
            println(
                "AUDIT-HEAD-FOREIGN seq=${it["seq"]} resource=${it["resourceType"]}/${it["resourceId"]} " +
                    "op=${it["operation"]} actor=${it["actorType"]}/${it["actorId"]}",
            )
        }
        // EXACTLY one link per (proposal, transition): a double write on any path fails here.
        val links = window.filter { it["resourceId"] in probe }
            .groupingBy { it["resourceId"] to it["operation"] }.eachCount()
        val expected = approvals.associate { (it.toString() to "payment-proposal.approved") to 1 } +
            revokedRows.associate { (it.toString() to "payment-proposal.system_rejected") to 1 }
        assertThat(links).isEqualTo(expected)
        assertChainHeadMatchesEnvelopeCount()
        assertThat(com.openbank.libs.audit.AuditChain.verify(auditEnvelopes()).intact).isTrue()
    }

    private fun timedMs(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / NANOS_PER_MS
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
    fun `an approval commits exactly one hash-linked audit envelope that binds the instruction and nothing else`() {
        val id = seedProposal()
        val hash = hashOf(id)
        val before = auditEnvelopes()
        val approveFrom = Instant.now()
        decide(id, "approve", hash, party).statusCode(200).body("status", equalTo("APPROVED"))
        val approveTo = Instant.now()
        decide(id, "approve", hash, party).statusCode(200) // the idempotent retry writes no second record

        val all = auditEnvelopes()
        val mine = all.drop(before.size)
        assertThat(mine).hasSize(1)
        // The whole producer chain still verifies, so the new link extends it rather than forking it.
        assertThat(com.openbank.libs.audit.AuditChain.verify(all).intact).isTrue()
        val envelope = mine.single()
        assertThat(envelope).containsEntry("producer", "delegation-service")
            .containsEntry("operation", "payment-proposal.approved")
            .containsEntry("resourceId", id.toString())
        @Suppress("UNCHECKED_CAST")
        assertThat(envelope["payload"] as Map<String, Any?>).containsEntry("payloadSha256", hash)
        val raw = com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(envelope)
        listOf(IBAN, "Elektrárna", "1250.50").forEach { assertThat(raw).doesNotContain(it) }
        assertActor(id, "payment-proposal.approved", "HUMAN", party.toString())

        Thread.sleep(OCCURRED_AT_GAP_MS) // so an execution stamped with the approval time is distinguishable
        val executeFrom = Instant.now()
        decide(id, "execution", hash, party, UUID.randomUUID()).statusCode(200)
        val executeTo = Instant.now()
        // Each record carries the time of ITS OWN transition (#18009 review): the execution outcome
        // must not inherit the approval's decidedAt.
        assertOccurredBetween(id, "payment-proposal.approved", approveFrom, approveTo)
        assertOccurredBetween(id, "payment-proposal.executed", executeFrom, executeTo)
        // The recorded execution outcome is the bank's, not the customer's.
        assertActor(id, "payment-proposal.executed", "SYSTEM", "delegation-service")
        // Every link of the chain has exactly one persisted record: the head never runs ahead.
        assertChainHeadMatchesEnvelopeCount()
    }

    private fun assertActor(proposal: UUID, operation: String, actorType: String, actorId: String) {
        val records = auditEnvelopes().filter {
            it["resourceId"] == proposal.toString() && it["operation"] == operation
        }
        assertThat(records).describedAs("$operation for $proposal").hasSize(1)
        assertThat(records.single()).containsEntry("actorType", actorType).containsEntry("actorId", actorId)
    }

    private fun assertOccurredBetween(proposal: UUID, operation: String, from: Instant, to: Instant) {
        val record = auditEnvelopes().single { it["resourceId"] == proposal.toString() && it["operation"] == operation }
        // The envelope keeps microseconds; the window bounds are taken around the HTTP call.
        assertThat(Instant.parse(record["occurredAt"] as String))
            .describedAs("%s occurredAt", operation)
            .isBetween(from.minusMillis(1), to.plusMillis(1))
    }

    private fun chainHeadSeq(): Long = jdbc().use { c ->
        c.createStatement().executeQuery("select seq from delegation_audit_chain_head").use {
            it.next()
            it.getLong(1)
        }
    }

    private fun assertChainHeadMatchesEnvelopeCount() {
        val chain = com.openbank.delegation.infrastructure.audit.DelegationAuditChainWriter.AGGREGATE_ID
        jdbc().use { c ->
            c.createStatement().executeQuery(
                "select h.seq, (select count(*) from delegation_outbox where aggregate_id = '$chain') " +
                    "from delegation_audit_chain_head h",
            ).use {
                it.next()
                assertThat(it.getLong(1)).isEqualTo(it.getLong(2))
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
    fun `approval commits checked mandate and fraud evidence with one outbox event`() {
        val evidence = ProposalFraudEvidence.Assessed(
            FraudVerdict.ALLOW,
            "v4",
            FraudVerdict.CHALLENGE,
            40,
            listOf("NEW_PAYEE", "HASTY_APPROVAL"),
            "mcp-channel-rules-v1",
        )
        val fraud = mockk<FraudProposalAssessmentAdapter>()
        coEvery { fraud.assess(any(), any()) } returns evidence
        QuarkusMock.installMockForType(fraud, FraudProposalAssessmentAdapter::class.java)
        val id = seedProposal(grant = seedGrant().also { seedMandate(it) })
        val hash = hashOf(id)

        decide(id, "approve", hash, party).statusCode(200).body("status", equalTo("APPROVED"))
        decide(id, "approve", hash, party).statusCode(200).body("status", equalTo("APPROVED"))

        jdbc().use { connection ->
            connection.prepareStatement(
                """
                select p.status, p.checked_mandate_id is not null, p.fraud_evidence_status,
                       p.fraud_verdict, p.fraud_shadow_verdict, p.fraud_shadow_score, o.payload
                  from delegation_payment_proposals p
                  join delegation_outbox o on o.aggregate_id = p.id and o.event_type = 'PaymentProposalApproved'
                 where p.id = ?
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.executeQuery().use { row ->
                    assertThat(row.next()).isTrue()
                    assertThat(row.getString(1)).isEqualTo("APPROVED")
                    assertThat(row.getBoolean(2)).isTrue()
                    assertThat(row.getString(3)).isEqualTo("ASSESSED")
                    assertThat(row.getString(4)).isEqualTo("ALLOW")
                    assertThat(row.getString(5)).isEqualTo("CHALLENGE")
                    assertThat(row.getInt(6)).isEqualTo(40)
                    assertThat(row.getString(7)).contains("\"fraudEvidence\"").contains("\"shadowScore\":40")
                    assertThat(row.next()).isFalse()
                }
            }
        }
        coVerify(exactly = 1) { fraud.assess(any(), any()) }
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
    fun `the proposal and receipt tables refuse TRUNCATE and DELETE`() {
        val approved = seedProposal()
        jdbc().use { c ->
            // A receipt row seeded directly: this test has no security context to approve through.
            c.createStatement().execute(
                "insert into delegation_approval_receipts (proposal_id, receipt_id, payload_sha256, mcp_client_id, " +
                    "grant_id, approved_at, audit_producer, audit_seq, audit_hash) values ('$approved', " +
                    "'${UUID.randomUUID()}', '${"a".repeat(64)}', 'x', '${grantOf(approved)}', now(), " +
                    "'delegation-service', 1, '${"b".repeat(64)}')",
            )
            org.assertj.core.api.Assertions.assertThatThrownBy {
                c.createStatement().execute("truncate delegation_payment_proposals")
            }.hasMessageContaining("append-only")
            org.assertj.core.api.Assertions.assertThatThrownBy {
                c.createStatement().execute("delete from delegation_payment_proposals where party_id = '$party'")
            }.hasMessageContaining("append-only")
            // A receipt is evidence of what the bank approved, so it is append-only too (V62).
            org.assertj.core.api.Assertions.assertThatThrownBy {
                c.createStatement().execute("truncate delegation_approval_receipts")
            }.hasMessageContaining("append-only")
            org.assertj.core.api.Assertions.assertThatThrownBy {
                c.createStatement().execute("delete from delegation_approval_receipts where proposal_id = '$approved'")
            }.hasMessageContaining("append-only")
        }
        assertThat(receiptColumn(approved, "status")).isEqualTo("PENDING")
    }

    // ---- the grant's own write path ----

    @Inject
    lateinit var grants: com.openbank.delegation.infrastructure.persistence.repository.DelegationRepositoryImpl

    @Inject
    lateinit var proposalRepository: PaymentProposalRepository

    @Inject
    lateinit var proposalService: PaymentProposalService

    @Inject
    lateinit var mandateStore: com.openbank.delegation.application.port.out.McpSpendingMandateRepository

    @Inject
    lateinit var connectStore: com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore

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
        // The bulk path is audited too: one SYSTEM rejection per changed row, never the customer's.
        listOf(good, malformed).forEach {
            assertActor(it, "payment-proposal.system_rejected", "SYSTEM", "delegation-service")
        }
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

    private fun hostedStatus(
        id: UUID,
        connection: UUID,
        asParty: UUID = party,
        client: String = CLIENT,
        keyThumbprint: String? = null,
    ) = given().queryParam("partyId", asParty).queryParam("mcpClientId", client).queryParam("connectionId", connection)
        .apply { keyThumbprint?.let { queryParam("keyThumbprint", it) } }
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

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `ADR-0400 the spending mandate refuses at create with the rule and no numbers`() {
        val grant = seedGrant()
        seedMandate(grant, perPayment = "1000.00")
        val body = create().statusCode(422)
            .body("code", equalTo("PROPOSAL_MANDATE_REFUSED"))
            .body("violations[0].code", equalTo("PER_PAYMENT_LIMIT"))
            .extract().asString()
        assertThat(body).doesNotContain("1000.00").doesNotContain(IBAN)
        assertThat(proposalCount()).isZero()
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
    fun `ADR-0400 the create precheck uses the binding period total - approved only`() {
        val grant = seedGrant()
        seedMandate(grant, perPeriod = "2000.00")
        seedProposal(grant = grant) // PENDING: never counted
        create(name = "Another beneficiary").statusCode(201)
        seedProposal(grant = grant, status = "APPROVED")
        create(name = "Third beneficiary").statusCode(422).body("violations[0].code", equalTo("PERIOD_LIMIT"))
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
    fun `ADR-0400 a mandate lowered after creation refuses the approval and leaves it PENDING`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, perPayment = "1000.00")
        decide(id, "approve", hashOf(id), party).statusCode(422)
            .body("violations[0].code", equalTo("PER_PAYMENT_LIMIT"))
        assertThat(rowStatus(id)).isEqualTo("PENDING")
        assertThat(outboxCount(id, "PaymentProposalApproved")).isZero()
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
    fun `ADR-0400 approvals of one grant cannot together pass the rolling total`() {
        val grant = seedGrant()
        val first = seedProposal(grant = grant)
        val second = seedProposal(grant = grant)
        seedMandate(grant, perPeriod = "2000.00")
        decide(first, "approve", hashOf(first), party).statusCode(200).body("status", equalTo("APPROVED"))
        decide(second, "approve", hashOf(second), party).statusCode(422)
            .body("violations[0].code", equalTo("PERIOD_LIMIT"))
        assertThat(rowStatus(second)).isEqualTo("PENDING")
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
    fun `ADR-0400 KNOWN payees are read at create - an untrusted payee is refused`() {
        val grant = seedGrant()
        seedMandate(grant, policy = "KNOWN_PAYEES")
        create().statusCode(422).body("violations[0].code", equalTo("PAYEE_NOT_ALLOWED"))
        seedTrustedPayee(IBAN)
        create().statusCode(201)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 approval re-reads KNOWN payees - a payee no longer trusted is refused`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, policy = "KNOWN_PAYEES")
        decide(id, "approve", hashOf(id), party).statusCode(422)
            .body("violations[0].code", equalTo("PAYEE_NOT_ALLOWED"))
        seedTrustedPayee(IBAN)
        decide(id, "approve", hashOf(id), party).statusCode(200).body("status", equalTo("APPROVED"))
            // ADR-0400 D7: the approve answer names the mandate it was checked against.
            .body("mandateId", org.hamcrest.Matchers.notNullValue())
            .body("mandateRevision", equalTo(0))
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 shortening a grant clamps its mandate expiry and publishes one clamp event`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, perPayment = "5000.00")
        jdbc().use { c ->
            c.createStatement().executeUpdate(
                "update delegation_grants set valid_to = now() + interval '1 hour' where id = '$grant'",
            )
            c.createStatement().executeQuery(
                "select m.expires_at = g.valid_to from mcp_spending_mandates m join delegation_grants g " +
                    "on g.id = m.grant_id where m.grant_id = '$grant'",
            ).use {
                it.next()
                assertThat(it.getBoolean(1)).isTrue()
            }
            // D8: the clamp is a mandate change, so it publishes exactly one event saying why.
            c.createStatement().executeQuery(
                "select count(*), min(payload::jsonb ->> 'reason'), min(payload::jsonb ->> 'mandateId') " +
                    "from delegation_outbox where aggregate_id = '$grant' and event_type = 'McpSpendingMandateChanged'",
            ).use {
                it.next()
                assertThat(it.getInt(1)).isEqualTo(1)
                assertThat(it.getString(2)).isEqualTo("GRANT_EXPIRY_CLAMP")
                assertThat(it.getString(3)).isNotBlank()
            }
        }
        decide(id, "approve", hashOf(id), party).statusCode(200)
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
    fun `ADR-0400 an unreadable trusted-payee set at create admits nothing and answers a stable 503`() {
        val grant = seedGrant()
        seedMandate(grant, policy = "KNOWN_PAYEES")
        seedTrustedPayee(IBAN)
        withTrustedPayeesUnreadable {
            create().statusCode(503).body("code", equalTo("MANDATE_CHECK_UNAVAILABLE"))
        }
        assertThat(proposalCount()).isZero()
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 an unreadable trusted-payee set at approval leaves the proposal PENDING with a stable 503`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, policy = "KNOWN_PAYEES")
        seedTrustedPayee(IBAN)
        withTrustedPayeesUnreadable {
            decide(id, "approve", hashOf(id), party).statusCode(503).body("code", equalTo("MANDATE_CHECK_UNAVAILABLE"))
        }
        assertThat(rowStatus(id)).isEqualTo("PENDING")
        assertThat(outboxCount(id, "PaymentProposalApproved")).isZero()
    }

    @Test
    fun `ADR-0400 the mandate expiry clamp trigger exists after migration`() {
        jdbc().use { c ->
            c.createStatement().executeQuery(
                "select count(*) from pg_trigger t join pg_class r on r.oid = t.tgrelid " +
                    "where t.tgname = 'trg_mcp_spending_mandate_clamp_to_grant' and r.relname = 'delegation_grants' " +
                    "and not t.tgisinternal and t.tgenabled <> 'D'",
            ).use {
                it.next()
                assertThat(it.getInt(1)).isEqualTo(1)
            }
        }
    }

    /** Fault injection: the trusted-payee table is unreachable for the duration of [block]. */
    private fun withTrustedPayeesUnreadable(block: () -> Unit) {
        jdbc().use { it.createStatement().executeUpdate("alter table trusted_payees rename to trusted_payees_fault") }
        try {
            block()
        } finally {
            jdbc().use {
                it.createStatement().executeUpdate("alter table trusted_payees_fault rename to trusted_payees")
            }
        }
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 the first mandate needs SCA even while mandates are not required`() {
        val grant = seedGrant()
        given().contentType(ContentType.JSON).header(HDR, party)
            .body(mapOf("currency" to "CZK", "maxPerPayment" to 100, "payeePolicy" to "KNOWN_PAYEES"))
            .put("/api/v1/delegations/mcp/grants/$grant/spending-mandate")
            .then().statusCode(403).body("code", equalTo("MANDATE_WIDENING_REQUIRES_SCA"))
        jdbc().use { c ->
            c.createStatement().executeQuery("select count(*) from mcp_spending_mandates where grant_id = '$grant'")
                .use {
                    it.next()
                    assertThat(it.getInt(1)).isZero()
                }
        }
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 a payee trusted at create and removed before approval is refused at approval`() {
        val grant = seedGrant()
        seedMandate(grant, policy = "KNOWN_PAYEES")
        seedTrustedPayee(IBAN)
        val id = seedProposal(grant = grant) // admitted while the payee was trusted
        jdbc().use {
            it.createStatement().executeUpdate(
                "update trusted_payees set status = 'REMOVED', removed_at = now() where entity_party_id = '$party'",
            )
        }
        decide(id, "approve", hashOf(id), party).statusCode(422)
            .body("violations[0].code", equalTo("PAYEE_NOT_ALLOWED"))
        assertThat(rowStatus(id)).isEqualTo("PENDING")
        assertThat(outboxCount(id, "PaymentProposalApproved")).isZero()
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 the customer ends one account's scope earlier - mandate clamped, both events, never later`() {
        val grant = seedGrant()
        seedMandate(grant, perPayment = "5000.00")
        val end = java.time.OffsetDateTime.now().plusHours(2).withNano(0)
        given().contentType(ContentType.JSON).header(HDR, party)
            .body(mapOf("validTo" to end.toString()))
            .put("/api/v1/delegations/mcp/grants/$grant/validity")
            .then().statusCode(200).body("grantId", equalTo(grant.toString()))
        assertThat(outboxCount(grant, "McpGrantValidityShortened")).isEqualTo(1)
        assertThat(outboxCount(grant, "McpSpendingMandateChanged")).isEqualTo(1)
        // Later than the current end is a new connect, never a customer-session edit.
        given().contentType(ContentType.JSON).header(HDR, party)
            .body(mapOf("validTo" to end.plusDays(1).toString()))
            .put("/api/v1/delegations/mcp/grants/$grant/validity")
            .then().statusCode(400)
        assertThat(outboxCount(grant, "McpGrantValidityShortened")).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 another customer cannot shorten a grant - 404 and nothing changes`() {
        val grant = seedGrant()
        given().contentType(ContentType.JSON).header(HDR, UUID.randomUUID())
            .body(mapOf("validTo" to java.time.OffsetDateTime.now().plusHours(2).withNano(0).toString()))
            .put("/api/v1/delegations/mcp/grants/$grant/validity")
            .then().statusCode(404)
        assertThat(outboxCount(grant, "McpGrantValidityShortened")).isZero()
    }

    @Test
    fun `ADR-0400 the approve answer carries the revision it was checked against, not a later edit`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, perPayment = "5000.00")
        // A mandate edit committed by another session WHILE the approval's transaction is open, after
        // the enforcer has checked revision 0. A read of the mandate after the approval (the bug this
        // pins) would see revision 1 and stamp it as the approval's evidence.
        val approved = onEventLoop {
            val actor = ProposalActor.Customer(party)
            proposalRepository.approveWithinMandate(id, actor, mandateRequired = false) { current ->
                jdbc().use { c ->
                    c.prepareStatement("update mcp_spending_mandates set revision = 1 where grant_id = ?").use {
                        it.setObject(1, grant)
                        it.executeUpdate()
                    }
                }
                current.approve(hashOf(id), java.time.OffsetDateTime.now())
            }
        }
        assertThat(approved?.proposal?.status?.name).isEqualTo("APPROVED")
        assertThat(approved?.checkedMandateRevision).isEqualTo(0L)
        assertThat(mandateRevision(grant)).isEqualTo(1L)
    }

    @Test
    fun `ADR-0400 the approval holds the grant lock while it checks the mandate`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, perPayment = "5000.00")
        var lockFree: Boolean? = null
        onEventLoop {
            val actor = ProposalActor.Customer(party)
            proposalRepository.approveWithinMandate(id, actor, mandateRequired = false) { current ->
                // Another session asks for the grant row the way every mandate writer does. While the
                // approval is open it must not get it, or an edit could commit between check and commit.
                lockFree = grantLockAvailable(grant)
                current.approve(hashOf(id), java.time.OffsetDateTime.now())
            }
        }
        assertThat(lockFree).isFalse()
        assertThat(grantLockAvailable(grant)).isTrue()
    }

    @Test
    fun `ADR-0400 a mandate write waits for the grant lock an approval holds`() {
        val grant = seedGrant()
        seedMandate(grant, perPayment = "5000.00")
        jdbc().use { holder ->
            holder.autoCommit = false
            holder.prepareStatement("select id from delegation_grants where id = ? for update").use {
                it.setObject(1, grant)
                it.executeQuery().close()
            }
            val write = java.util.concurrent.CompletableFuture.supplyAsync {
                onEventLoop {
                    mandateStore.write(0L, grant, null) { stored ->
                        com.openbank.delegation.domain.event.McpSpendingMandateChanged(
                            aggregateId = grant,
                            mandateId = stored?.id,
                            partyId = party,
                            mcpClientId = CLIENT,
                            revision = -1,
                            payeePolicy = null,
                            removed = true,
                            widened = true,
                            scaConsumed = false,
                            occurredAt = java.time.Instant.now(),
                        )
                    }
                }
            }
            // Proven, not timed: the write's session is observed WAITING on a lock on the grant row.
            assertThat(awaitBlockedBy(holder))
                .describedAs { "the write must wait for the grant lock; write done=${write.isDone}" }
                .isTrue()
            assertThat(write.isDone).isFalse()
            holder.commit()
            write.get(LOCK_RELEASE_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
        }
        val left = jdbc().use { c ->
            c.prepareStatement("select count(*) from mcp_spending_mandates where grant_id = ?").use {
                it.setObject(1, grant)
                it.executeQuery().use { r ->
                    r.next()
                    r.getInt(1)
                }
            }
        }
        assertThat(left).isZero()
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 a retried approval answers with the mandate revision of the first approval`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, perPayment = "5000.00")
        val first = decide(id, "approve", hashOf(id), party).statusCode(200).extract().jsonPath()
        // The mandate moves on after the approval; the retry must still report what bound it.
        jdbc().use { c ->
            c.prepareStatement("update mcp_spending_mandates set revision = 7 where grant_id = ?").use {
                it.setObject(1, grant)
                it.executeUpdate()
            }
        }
        val retry = decide(id, "approve", hashOf(id), party).statusCode(200).extract().jsonPath()
        assertThat(first.getString("mandateId")).isNotNull()
        assertThat(retry.getString("mandateId")).isEqualTo(first.getString("mandateId"))
        assertThat(first.getLong("mandateRevision")).isZero()
        assertThat(retry.getLong("mandateRevision")).isEqualTo(first.getLong("mandateRevision"))
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 the checked mandate is write-once - a later update cannot rewrite the evidence`() {
        val grant = seedGrant()
        val id = seedProposal(grant = grant)
        seedMandate(grant, perPayment = "5000.00")
        decide(id, "approve", hashOf(id), party).statusCode(200).body("mandateRevision", equalTo(0))
        // An otherwise legal transition (APPROVED -> EXECUTION_FAILED, revision + 1) that also rewrites the
        // evidence: only the write-once guard can refuse it.
        val refused = jdbc().use { c ->
            runCatching {
                c.prepareStatement(
                    "update delegation_payment_proposals set status = 'EXECUTION_FAILED', revision = revision + 1, " +
                        "checked_mandate_revision = 99 where id = ?",
                ).use {
                    it.setObject(1, id)
                    it.executeUpdate()
                }
            }.exceptionOrNull()
        }
        assertThat(refused).isNotNull().hasMessageContaining("write-once")
        assertThat(rowStatus(id)).isEqualTo("APPROVED")
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = SUB), Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `ADR-0400 a validity shortening that loses its compare-and-set answers 409 MANDATE_CHANGED`() {
        val grant = seedGrant()
        val end = java.time.OffsetDateTime.now().plusHours(2).withNano(0)
        jdbc().use { holder ->
            holder.autoCommit = false
            // Another writer moves the grant's end and holds the row: the PUT reads the old end, then
            // its compare-and-set waits behind this lock and re-checks against the committed value.
            holder.prepareStatement("update delegation_grants set valid_to = now() + interval '3 hours' where id = ?")
                .use {
                    it.setObject(1, grant)
                    it.executeUpdate()
                }
            // The release runs off the test thread; the HTTP call stays ON it (RestAssured's object
            // mapping needs the test classloader).
            val released = onTestClassLoaderThread {
                try {
                    awaitBlockedBy(holder)
                } finally {
                    holder.commit()
                }
            }
            val answer = given().contentType(ContentType.JSON).header(HDR, party)
                .body(mapOf("validTo" to end.toString()))
                .put("/api/v1/delegations/mcp/grants/$grant/validity")
                .then().extract()
            assertThat(released.get(LOCK_RELEASE_SECONDS, java.util.concurrent.TimeUnit.SECONDS))
                .describedAs("the PUT must have waited at its compare-and-set").isTrue()
            assertThat(answer.statusCode()).describedAs(answer.asString()).isEqualTo(409)
            assertThat(answer.asString()).contains("MANDATE_CHANGED")
        }
        assertThat(outboxCount(grant, "McpGrantValidityShortened")).isZero()
    }

    /**
     * Bounded poll: is some session BLOCKED BY [holder]? The blocker relation comes from
     * pg_blocking_pids (the lock manager), so no query text is matched; the candidate sessions are
     * still enumerated from pg_stat_activity, which lists every backend's pid to any role (the app
     * and this test also connect as the same role). Each poll uses a FRESH autocommit connection,
     * because pg_stat_activity is snapshotted once per transaction.
     */
    private fun awaitBlockedBy(holder: Connection): Boolean {
        val holderPid = backendPid(holder)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(LOCK_RELEASE_SECONDS)
        while (System.nanoTime() < deadline) {
            if (sessionsBlockedBy(holderPid) > 0) return true
            Thread.sleep(LOCK_POLL_MS)
        }
        return false
    }

    /** Off the test thread but WITH its context classloader (JDBC driver lookup needs it). */
    private fun <T> onTestClassLoaderThread(block: () -> T): java.util.concurrent.CompletableFuture<T> {
        val loader = Thread.currentThread().contextClassLoader
        val result = java.util.concurrent.CompletableFuture<T>()
        Thread {
            Thread.currentThread().contextClassLoader = loader
            runCatching(block).fold(result::complete, result::completeExceptionally)
        }.start()
        return result
    }

    private fun backendPid(c: Connection): Int {
        val rows = c.prepareStatement("select pg_backend_pid()").executeQuery()
        check(rows.next())
        return rows.getInt(1)
    }

    /** Closing the connection closes its statement and result set; kept flat for detekt. */
    private fun sessionsBlockedBy(holderPid: Int): Int {
        val observer = jdbc()
        try {
            val query = observer.prepareStatement(BLOCKED_BY_SQL)
            query.setInt(1, holderPid)
            val rows = query.executeQuery()
            return if (rows.next()) rows.getInt(1) else 0
        } finally {
            observer.close()
        }
    }

    private fun grantLockAvailable(grant: UUID): Boolean = jdbc().use { c ->
        c.autoCommit = false
        try {
            c.prepareStatement("select id from delegation_grants where id = ? for update nowait").use {
                it.setObject(1, grant)
                it.executeQuery().close()
            }
            true
        } catch (e: java.sql.SQLException) {
            check(e.sqlState == "55P03") { "unexpected ${e.sqlState}: ${e.message}" }
            false
        } finally {
            c.rollback()
        }
    }

    private fun mandateRevision(grant: UUID): Long = jdbc().use { c ->
        c.prepareStatement("select revision from mcp_spending_mandates where grant_id = ?").use { s ->
            s.setObject(1, grant)
            s.executeQuery().use { r ->
                check(r.next())
                r.getLong(1)
            }
        }
    }

    private fun seedTrustedPayee(iban: String) = jdbc().use { c ->
        c.prepareStatement(
            "insert into trusted_payees (id, entity_party_id, iban, name, status, added_at, added_by_approval_id) " +
                "values (?, ?, ?, 'Payee', 'ACTIVE', now(), ?)",
        ).use { s ->
            s.setObject(1, UUID.randomUUID())
            s.setObject(2, party)
            s.setString(3, iban)
            s.setObject(4, UUID.randomUUID())
            s.executeUpdate()
        }
    }

    private fun seedMandate(
        grant: UUID,
        perPayment: String? = null,
        perPeriod: String? = null,
        policy: String = "ANY_PAYEE",
    ) = jdbc().use { c ->
        c.prepareStatement(
            """
            insert into mcp_spending_mandates (id, grant_id, currency, max_per_payment, max_per_period,
                period_seconds, payee_policy, expires_at, revision, updated_at)
            values (?, ?, 'CZK', ?, ?, ?, ?, null, 0, now())
            """.trimIndent(),
        ).use { s ->
            s.setObject(1, UUID.randomUUID())
            s.setObject(2, grant)
            s.setBigDecimal(3, perPayment?.let { BigDecimal(it) })
            s.setBigDecimal(4, perPeriod?.let { BigDecimal(it) })
            if (perPeriod == null) s.setNull(5, java.sql.Types.BIGINT) else s.setLong(5, SEVEN_DAYS)
            s.setString(6, policy)
            s.executeUpdate()
        }
    }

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
        status: String = "PENDING",
    ): UUID {
        val id = UUID.randomUUID()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into delegation_payment_proposals
                    (id, party_id, grant_id, mcp_client_id, operation_type, debtor_account_id, creditor_iban,
                     creditor_name, amount, currency, payload_sha256, status, created_at, expires_at, synthetic,
                     decided_at)
                values (?, ?, ?, ?, 'DOMESTIC_PAYMENT', ?, ?, ?, 1250.50, 'CZK', ?, ?, ?, ?, ?, ?)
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
                s.setString(9, status)
                s.setTimestamp(10, Timestamp.from(createdAt))
                s.setTimestamp(11, Timestamp.from(createdAt.plus(24, ChronoUnit.HOURS)))
                s.setBoolean(12, synthetic)
                s.setTimestamp(13, if (status == "PENDING") null else Timestamp.from(Instant.now()))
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

    /** The producer's chain in sequence order, decoded the way an offline verifier reads it. */
    private fun auditEnvelopes(): List<Map<String, Any?>> = jdbc().use { c ->
        // The links are rows of the lifecycle outbox under the producer's chain aggregate id.
        val chain = com.openbank.delegation.infrastructure.audit.DelegationAuditChainWriter.AGGREGATE_ID
        val sql = "select payload from delegation_outbox where aggregate_id = '$chain'"
        c.createStatement().executeQuery(sql).use { rs ->
            val mapper = com.fasterxml.jackson.databind.ObjectMapper()
            buildList {
                while (rs.next()) {
                    @Suppress("UNCHECKED_CAST")
                    add(mapper.readValue(rs.getString(1), Map::class.java) as Map<String, Any?>)
                }
            }.sortedBy { (it["seq"] as Number).toLong() }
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
        const val LOCK_POLL_MS = 50L
        const val BLOCKED_BY_SQL = "select count(*) from pg_stat_activity where ? = any(pg_blocking_pids(pid))"
        const val LOCK_RELEASE_SECONDS = 10L
        const val CLIENT = "mcp-hosted-reference"
        const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
        const val IBAN = "CZ6508000000192000145399"
        const val OCCURRED_AT_GAP_MS = 50L
        const val CONTENDED_WRITES = 20
        const val CONTENTION_TIMEOUT_S = 60L
        const val NANOS_PER_MS = 1_000_000L
        const val DEADLOCK_ROUNDS = 5
        const val CONNECTION_GRANTS = 3
        const val STALE_ROWS = 3
        const val SERVER_ERROR = 500
        const val SEVEN_DAYS = 604_800L
    }
}

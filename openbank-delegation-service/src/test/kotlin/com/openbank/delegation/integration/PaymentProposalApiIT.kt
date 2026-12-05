// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.integration

import com.openbank.delegation.application.port.out.OwnershipVerdict
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.application.usecase.PaymentProposalService
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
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
        // Only this test's two receipts may be due, so both are in the job's first lease batch.
        jdbc().use { c -> c.createStatement().execute("delete from delegation_approval_receipts") }
        val bad = seedProposal()
        decide(bad, "approve", hashOf(bad), party).statusCode(200)
        val good = seedProposal()
        decide(good, "approve", hashOf(good), party).statusCode(200)
        val signing =
            io.mockk.mockk<com.openbank.delegation.infrastructure.receipt.ReceiptSigningService>(relaxed = true)
        io.mockk.coEvery { signing.sign(bad) } throws
            com.openbank.delegation.application.port.out.ReceiptSignerUnavailableException("signer_unavailable: test")
        io.mockk.coEvery { signing.sign(good) } returns true
        val job = com.openbank.delegation.infrastructure.receipt.ReceiptSigningJob(signing, true)

        onEventLoop { job.signDue() }
        io.mockk.coVerify(exactly = 1) { signing.sign(good) }
        assertThat(receiptColumn(bad, "attempt_count")).isEqualTo("1")
        assertThat(receiptColumn(bad, "last_error")).isEqualTo("signer_unavailable")
        assertThat(receiptColumn(bad, "lease_owner")).isNull()
        assertThat(receiptColumn(bad, "case when next_attempt_at > now() then 'later' end")).isEqualTo("later")

        // Backed off: the next pass does not lease the failed row again.
        onEventLoop { job.signDue() }
        io.mockk.coVerify(exactly = 1) { signing.sign(bad) }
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
        // A second pass (another replica, a lost lease) never signs twice.
        assertThat(onEventLoop { receiptSigning.sign(id) }).isFalse()
        assertThat(receiptColumn(id, "signature")).isEqualTo(signature)
        assertThat(outboxCount(id, "PaymentProposalReceiptSigned")).isEqualTo(1)
    }

    @Inject
    lateinit var receiptSigning: com.openbank.delegation.infrastructure.receipt.ReceiptSigningService

    @Inject
    lateinit var receiptSigner: com.openbank.delegation.application.port.out.ReceiptSigner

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
        val revokedGrant = grantOf(seedProposal())
        repeat(CONTENDED_WRITES - 1) { seedProposal(grant = revokedGrant) }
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
        assertThat(chainHeadSeq() - before).isEqualTo((CONTENDED_WRITES * 2).toLong())
        assertThat(chainHeadSeq()).isEqualTo(auditEnvelopes().size.toLong())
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
        assertThat(chainHeadSeq()).isEqualTo(auditEnvelopes().size.toLong())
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
        const val MCP = "service-account-openbank-mcp"
        const val EDGE = "service-account-openbank-edge"
        const val SUB = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"
        const val HDR = "X-Customer-Party-Id"
        const val CLIENT = "mcp-hosted-reference"
        const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
        const val IBAN = "CZ6508000000192000145399"
        const val OCCURRED_AT_GAP_MS = 50L
        const val CONTENDED_WRITES = 20
        const val CONTENTION_TIMEOUT_S = 60L
        const val NANOS_PER_MS = 1_000_000L
    }
}

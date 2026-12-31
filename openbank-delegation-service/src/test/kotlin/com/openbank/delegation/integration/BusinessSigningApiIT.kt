// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.application.port.out.ActingForEntity
import com.openbank.delegation.application.port.out.MandateDirectory
import com.openbank.delegation.application.port.out.MandateDirectoryUnavailableException
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.path.json.JsonPath
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.within
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * ADR-0312 by effect: real HTTP through the resource, OPA advisory as in every IT here, a real
 * Postgres (Testcontainers) behind the reactive repository, and only the two outbound systems —
 * party-service's register and sca-service — replaced by stateful fakes that behave as those
 * services do. Each test names the guard it proves; the PR's sabotage table lists which one goes
 * red when that guard is removed.
 */
@QuarkusTest
@TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API"])
@QuarkusTestResource(BusinessSigningApiIT.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class BusinessSigningApiIT {

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> = InMemoryConnector.switchOutgoingChannelsToInMemory(
            "delegation-events-out",
            "spend-reservation-state-out",
            "approval-events-out",
        )

        override fun stop() = InMemoryConnector.clear()
    }

    private val register = FakeMandateDirectory()
    private val sca = FakeApprovalSca()

    private val entity = UUID.randomUUID()
    private val alice = UUID.randomUUID()
    private val bob = UUID.randomUUID()
    private val carol = UUID.randomUUID()

    @Inject
    lateinit var mandateSeam: SwitchableMandateDirectory

    @Inject
    lateinit var scaSeam: SwitchableApprovalSca

    @BeforeEach
    fun installFakes() {
        mandateSeam.delegate = register
        scaSeam.delegate = sca
    }

    @Test
    fun `a consumed payment challenge only replays its original frozen payload`() {
        register.joint(entity, 2, alice, bob)
        val challenge = sca.initiator(alice)
        val original = paymentBody(alice, challenge)
        val created = post("/approval-requests", original).then().statusCode(HTTP_CREATED).extract().jsonPath()
        val id = created.getString("id")
        val compared = sca.initiatorLinks.getValue(challenge)
        assertThat(compared.amount?.amount).isEqualByComparingTo("120000")
        assertThat(compared.amount?.currency).isEqualTo("CZK")
        assertThat(compared.creditor).isEqualTo(CREDITOR)

        val replay = post("/approval-requests", original).then().statusCode(HTTP_CREATED).extract().jsonPath()
        assertThat(replay.getString("id")).isEqualTo(id)
        assertThat(replay.getString("payloadSha256")).isEqualTo(created.getString("payloadSha256"))

        val changed = post("/approval-requests", paymentBody(alice, challenge, amount = "120001.00"))
        assertThat(changed.statusCode).isEqualTo(409)
        assertThat(changed.jsonPath().getString("code")).isEqualTo("SCA_CHALLENGE_USED")
        assertThat(get(UUID.fromString(id)).getString("status")).isEqualTo("PENDING")
        val ids = RestAssured.given().get("/api/v1/entities/$entity/approval-requests")
            .then().statusCode(HTTP_OK).extract().jsonPath().getList<String>("data.id")
        assertThat(ids).containsExactly(id)
    }

    // ------------------------------------------------------------------ happy path + events

    @Test
    fun `a JOINT register holds the payment until a second distinct human signs, then releases once`() {
        register.joint(entity, 2, alice, bob, carol)
        register.names[entity] = "Dodavatel s.r.o."
        register.people[alice] = "Jana Nováková"
        val created = createPayment(alice)
        assertThat(created.getString("status")).isEqualTo("PENDING")
        assertThat(created.getInt("required")).isEqualTo(2)
        assertThat(created.getInt("collected")).isEqualTo(1)
        val id = UUID.fromString(created.getString("id"))
        val sha = created.getString("payloadSha256")

        // Tell every eligible signer who has not signed — never the initiator.
        val requested = outboxPayload(id, "APPROVAL_REQUESTED")
        assertThat(requested).contains(bob.toString(), carol.toString())
        assertThat(recipientsOf(requested)).doesNotContain(alice.toString())
        // The flat v1 fields notification-service (#10313) reads.
        val v1 = JsonPath(requested)
        assertThat(v1.getString("type")).isEqualTo("APPROVAL_REQUESTED")
        assertThat(v1.getString("approvalId")).isEqualTo(id.toString())
        assertThat(v1.getString("initiatorPartyId")).isEqualTo(alice.toString())
        assertThat(v1.getString("entityName")).isEqualTo("Dodavatel s.r.o.")
        assertThat(v1.getString("initiatorName")).isEqualTo("Jana Nováková")
        assertThat(v1.getString("amount")).isEqualTo("120000.00")
        assertThat(v1.getString("currency")).isEqualTo("CZK")
        assertThat(v1.getString("payeeName")).isEqualTo("Dodavatel s.r.o.")
        assertThat(v1.getString("kind")).isEqualTo("PAYMENT")
        assertThat(v1.getInt("schemaVersion")).isEqualTo(1)
        assertThat(
            java.time.Instant.parse(v1.getString("expiresAt")),
        ).describedAs("ISO-8601, as the consumer parses it").isAfter(java.time.Instant.now())

        val signed = sign(id, bob, sca.approval(bob, id, sha))
        assertThat(signed.statusCode).isEqualTo(HTTP_OK)
        assertThat(signed.jsonPath().getString("status")).isEqualTo("APPROVED")
        assertThat(outboxCount(id, "APPROVAL_COMPLETED")).isEqualTo(1)

        val claim = claim(id)
        assertThat(claim.statusCode).isEqualTo(HTTP_OK)
        assertThat(claim.jsonPath().getString("payload.railRequest.creditorAccountNumber")).isEqualTo("19-2000145399")

        val result = post("/approval-requests/$id/release-result", mapOf("ok" to true, "releaseRef" to "DOM-123"))
        assertThat(result.statusCode).isEqualTo(HTTP_OK)
        assertThat(result.jsonPath().getString("releaseRef")).isEqualTo("DOM-123")
        assertThat(outboxCount(id, "PAYMENT_RELEASED")).isEqualTo(1)
    }

    @Test
    fun `a payment that is already held is signed and released without checking the initiator again`() {
        register.joint(entity, 2, alice, bob)
        val original = paymentBody(alice, sca.initiator(alice))
        val created = post("/approval-requests", original).then().statusCode(HTTP_CREATED).extract().jsonPath()
        val id = UUID.fromString(created.getString("id"))
        // From here on the initiator's challenge would no longer pass.
        sca.initiatorChallenges.clear()

        val replay = post("/approval-requests", original).then().statusCode(HTTP_CREATED).extract().jsonPath()
        assertThat(replay.getString("id")).isEqualTo(id.toString())
        // The replay reads the stored value: the database keeps microseconds, the first answer nanoseconds.
        assertThat(Instant.parse(replay.getString("expiresAt")))
            .isCloseTo(Instant.parse(created.getString("expiresAt")), within(1, ChronoUnit.MILLIS))
        val signed = sign(id, bob, sca.approval(bob, id, created.getString("payloadSha256")))
        assertThat(signed.jsonPath().getString("status")).isEqualTo("APPROVED")
        assertThat(claim(id).statusCode).isEqualTo(HTTP_OK)
    }

    // ------------------------------------------------------------------ guard: initiator-not-cosigner

    @Test
    fun `the initiator can never count as a co-signer`() {
        register.joint(entity, 2, alice, bob)
        val created = createPayment(alice)
        val id = UUID.fromString(created.getString("id"))

        val again = sign(id, alice, sca.approval(alice, id, created.getString("payloadSha256")))

        assertThat(again.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(again.jsonPath().getString("code")).isEqualTo("ALREADY_SIGNED")
        assertThat(get(id).getString("status")).isEqualTo("PENDING")
        assertThat(get(id).getInt("collected")).isEqualTo(1)
    }

    // ------------------------------------------------------------------ guard: distinct signer

    @Test
    fun `the same person counts once, however many ceremonies they complete`() {
        register.joint(entity, 3, alice, bob, carol)
        val created = createPayment(alice)
        val id = UUID.fromString(created.getString("id"))
        val sha = created.getString("payloadSha256")
        assertThat(sign(id, bob, sca.approval(bob, id, sha)).statusCode).isEqualTo(HTTP_OK)

        val second = sign(id, bob, sca.approval(bob, id, sha))

        assertThat(second.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(second.jsonPath().getString("code")).isEqualTo("ALREADY_SIGNED")
        assertThat(get(id).getInt("collected")).isEqualTo(2)
        assertThat(get(id).getString("status")).isEqualTo("PENDING")
    }

    // ------------------------------------------------------------------ guard: live mandate at signing

    @Test
    fun `a signer whose mandate was revoked after the request was created cannot sign`() {
        register.joint(entity, 2, alice, bob)
        val created = createPayment(alice)
        val id = UUID.fromString(created.getString("id"))
        val challenge = sca.approval(bob, id, created.getString("payloadSha256"))
        register.revoke(entity, bob)

        val response = sign(id, bob, challenge)

        assertThat(response.statusCode).isEqualTo(HTTP_FORBIDDEN)
        assertThat(response.jsonPath().getString("code")).isEqualTo("MANDATE_NOT_ACTIVE")
        assertThat(sca.consumeCalls).describedAs("a refused signer's ceremony is not spent").doesNotContain(challenge)
        assertThat(get(id).getString("status")).isEqualTo("PENDING")
    }

    // ------------------------------------------------------------------ guard: live mandate at release

    @Test
    fun `a round that no longer holds at release is refused`() {
        register.joint(entity, 2, alice, bob)
        val created = createPayment(alice)
        val id = UUID.fromString(created.getString("id"))
        sign(id, bob, sca.approval(bob, id, created.getString("payloadSha256")))
        register.revoke(entity, bob)

        val response = claim(id)

        assertThat(response.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(response.jsonPath().getString("code")).isEqualTo("MANDATE_LAPSED")
        assertThat(get(id).getString("status")).isEqualTo("APPROVED")
    }

    // ------------------------------------------------------------------ guard: dynamic linking

    @Test
    fun `a challenge linked to a different payload does not sign`() {
        register.joint(entity, 2, alice, bob)
        val created = createPayment(alice)
        val id = UUID.fromString(created.getString("id"))
        val forged = sca.approval(bob, id, "0".repeat(SHA_LENGTH))

        val response = sign(id, bob, forged)

        assertThat(response.statusCode).isEqualTo(HTTP_FORBIDDEN)
        assertThat(response.jsonPath().getString("code")).isEqualTo("SCA_NOT_LINKED")
        assertThat(get(id).getInt("collected")).isEqualTo(1)
    }

    @Test
    fun `an initiator whose payment SCA was not consumed cannot create a held payment`() {
        register.joint(entity, 2, alice, bob)
        val response = post(
            "/approval-requests",
            paymentBody(alice, UUID.randomUUID()),
        )
        assertThat(response.statusCode).isEqualTo(HTTP_FORBIDDEN)
        assertThat(response.jsonPath().getString("code")).isEqualTo("SCA_NOT_VERIFIED")
    }

    // ------------------------------------------------------------------ guard: single-use release

    @Test
    fun `concurrent release claims have exactly one winner`() {
        register.joint(entity, 2, alice, bob)
        val created = createPayment(alice)
        val id = UUID.fromString(created.getString("id"))
        sign(id, bob, sca.approval(bob, id, created.getString("payloadSha256")))

        val barrier = CyclicBarrier(RACERS)
        val pool = Executors.newFixedThreadPool(RACERS)
        val statuses = try {
            (1..RACERS).map {
                pool.submit<Int> {
                    barrier.await(BARRIER_SECONDS, TimeUnit.SECONDS)
                    claim(id).statusCode
                }
            }.map { it.get(CALL_SECONDS, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertThat(statuses.count { it == HTTP_OK }).isEqualTo(1)
        assertThat(statuses.count { it == HTTP_CONFLICT }).isEqualTo(RACERS - 1)
        assertThat(get(id).getString("status")).isEqualTo("RELEASED")
        assertThat(claim(id).statusCode).describedAs("a later claim is refused too").isEqualTo(HTTP_CONFLICT)
    }

    // ------------------------------------------------------------------ guard: expiry

    @Test
    fun `an expired request can be neither signed nor released`() {
        register.joint(entity, 2, alice, bob)
        val created = createPayment(alice, expiresInSeconds = 1)
        val id = UUID.fromString(created.getString("id"))
        Thread.sleep(EXPIRY_WAIT_MILLIS)

        val response = sign(id, bob, sca.approval(bob, id, created.getString("payloadSha256")))

        assertThat(response.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(response.jsonPath().getString("code")).isEqualTo("EXPIRED")
        assertThat(claim(id).statusCode).isEqualTo(HTTP_CONFLICT)
    }

    // ------------------------------------------------------------------ guard: trusted payee only after approval

    @Test
    fun `a payee becomes trusted only when the full round completes`() {
        register.joint(entity, 2, alice, bob)
        val proposal = post(
            "/trusted-payees",
            mapOf(
                "initiatorPartyId" to alice,
                "iban" to "CZ65 0800 0000 1920 0014 5399",
                "name" to "Dodavatel s.r.o.",
            ),
        )
        assertThat(proposal.statusCode).isEqualTo(HTTP_ACCEPTED)
        val id = UUID.fromString(proposal.jsonPath().getString("id"))
        val sha = proposal.jsonPath().getString("payloadSha256")
        assertThat(proposal.jsonPath().getInt("required")).isEqualTo(2)

        assertThat(evaluate().getBoolean("trusted")).describedAs("pending ⇒ not trusted").isFalse()
        assertThat(sign(id, alice, sca.approval(alice, id, sha)).jsonPath().getString("status")).isEqualTo("PENDING")
        assertThat(evaluate().getBoolean("trusted")).describedAs("one of two ⇒ not trusted").isFalse()
        assertThat(sign(id, bob, sca.approval(bob, id, sha)).jsonPath().getString("status")).isEqualTo("APPROVED")

        val after = evaluate()
        assertThat(after.getBoolean("trusted")).isTrue()
        assertThat(after.getInt("required")).isEqualTo(1)
    }

    // ------------------------------------------------------------------ guard: policy change needs the full round

    @Test
    fun `a policy change needs the strictest round even when the first band needs one signature`() {
        register.joint(entity, 2, alice, bob)
        seedPolicy(
            """[{"maxAmount":{"amount":"50000","currency":"CZK"},"currency":"CZK","requiredSignatures":1},
               {"requiredSignatures":2}]""",
        )
        val proposal = RestAssured.given().contentType(ContentType.JSON)
            .body(mapOf("initiatorPartyId" to alice, "rules" to listOf(mapOf("requiredSignatures" to 1))))
            .put("/api/v1/entities/$entity/signing-policy")
        assertThat(proposal.statusCode).isEqualTo(HTTP_ACCEPTED)
        val id = UUID.fromString(proposal.jsonPath().getString("id"))
        val sha = proposal.jsonPath().getString("payloadSha256")
        assertThat(proposal.jsonPath().getInt("required")).isEqualTo(2)

        assertThat(sign(id, alice, sca.approval(alice, id, sha)).jsonPath().getString("status")).isEqualTo("PENDING")
        assertThat(policy().getInt("version")).describedAs("unchanged until the round completes").isEqualTo(1)
        assertThat(sign(id, bob, sca.approval(bob, id, sha)).jsonPath().getString("status")).isEqualTo("APPROVED")
        assertThat(policy().getInt("version")).isEqualTo(2)
        assertThat(policy().getList<Any>("rules")).hasSize(1)
    }

    @Test
    fun `a null entry in a proposed policy or signer group is a 400`() {
        register.joint(entity, 2, alice, bob)
        val rules = RestAssured.given().contentType(ContentType.JSON)
            .body("""{"initiatorPartyId":"$alice","rules":[null]}""")
            .put("/api/v1/entities/$entity/signing-policy")
        assertThat(rules.statusCode).isEqualTo(HTTP_BAD_REQUEST)

        val members = RestAssured.given().contentType(ContentType.JSON)
            .body("""{"initiatorPartyId":"$alice","id":"g1","name":"Group","memberPartyIds":["$alice",null]}""")
            .post("/api/v1/entities/$entity/signer-groups")
        assertThat(members.statusCode).isEqualTo(HTTP_BAD_REQUEST)
    }

    @Test
    fun `a null account in a new portfolio is a 400`() {
        val response = RestAssured.given().contentType(ContentType.JSON)
            .header("X-Customer-Party-Id", alice.toString())
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .body("""{"ownerPartyId":"$alice","name":"Portfolio","accountIds":[null]}""")
            .post("/api/v1/delegation-portfolios")
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(HTTP_BAD_REQUEST)
    }

    // ------------------------------------------------------------------ guard: no notification before the initiator signs

    @Test
    fun `an administrative request stays silent and co-signer-proof until its initiator signs`() {
        register.joint(entity, 2, alice, bob)
        val proposal = post(
            "/trusted-payees",
            mapOf(
                "initiatorPartyId" to alice,
                "iban" to CREDITOR,
                "name" to "Dodavatel s.r.o.",
            ),
        )
        assertThat(proposal.statusCode).isEqualTo(HTTP_ACCEPTED)
        val id = UUID.fromString(proposal.jsonPath().getString("id"))
        val sha = proposal.jsonPath().getString("payloadSha256")
        assertThat(proposal.jsonPath().getString("status")).isEqualTo("AWAITING_INITIATOR")
        assertThat(proposal.jsonPath().getInt("collected")).isZero()
        assertThat(sha).hasSize(SHA_LENGTH)
        assertThat(
            outboxCount(id, "APPROVAL_REQUESTED"),
        ).describedAs("nobody is told before the initiator signs").isZero()

        val early = sign(id, bob, sca.approval(bob, id, sha))
        assertThat(early.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(early.jsonPath().getString("code")).isEqualTo("AWAITING_INITIATOR")

        val first = sign(id, alice, sca.approval(alice, id, sha))
        assertThat(first.jsonPath().getString("status")).isEqualTo("PENDING")
        assertThat(first.jsonPath().getInt("collected")).isEqualTo(1)
        val requested = outboxPayload(id, "APPROVAL_REQUESTED")
        assertThat(recipientsOf(requested)).containsExactly(bob.toString())
        assertThat(JsonPath(requested).getString("entityPartyId")).isEqualTo(entity.toString())
        assertThat(outboxCount(id, "APPROVAL_SIGNED")).isZero()

        val duplicate = post(
            "/trusted-payees",
            mapOf(
                "initiatorPartyId" to alice,
                "iban" to CREDITOR,
                "name" to "Dodavatel s.r.o.",
            ),
        )
        assertThat(duplicate.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(duplicate.jsonPath().getString("code")).isEqualTo("PAYEE_CHANGE_PENDING")
    }

    @Test
    fun `a retried payment creation replays the original request`() {
        register.joint(entity, 2, alice, bob)
        val challenge = sca.initiator(alice)
        val first = post("/approval-requests", paymentBody(alice, challenge))
        val retry = post("/approval-requests", paymentBody(alice, challenge))
        assertThat(first.statusCode).isEqualTo(HTTP_CREATED)
        assertThat(retry.statusCode).isEqualTo(HTTP_CREATED)
        assertThat(retry.jsonPath().getString("id")).isEqualTo(first.jsonPath().getString("id"))
    }

    // ------------------------------------------------------------------ reads

    @Test
    fun `a signer sees what waits for them across entities, and a rejection closes the request`() {
        register.joint(entity, 2, alice, bob)
        register.names[entity] = "Dodavatel s.r.o."
        val created = createPayment(alice)
        val id = UUID.fromString(created.getString("id"))

        val list = RestAssured.given().get("/api/v1/entities/$entity/approval-requests?status=PENDING&signer=$bob")
            .then().statusCode(HTTP_OK).extract().jsonPath()
        assertThat(list.getList<Any>("data")).hasSize(1)

        val pending = RestAssured.given().get(
            "/api/v1/parties/$bob/approval-requests/pending",
        ).then().statusCode(HTTP_OK)
            .extract().jsonPath()
        assertThat(pending.getInt("total")).isEqualTo(1)
        assertThat(pending.getString("entities[0].entityName")).isEqualTo("Dodavatel s.r.o.")
        val initiatorView = RestAssured.given().get("/api/v1/parties/$alice/approval-requests/pending").then()
            .extract().jsonPath()
        assertThat(initiatorView.getInt("total")).describedAs("nothing waits for the initiator").isZero()

        val rejected = post("/approval-requests/$id/rejection", mapOf("partyId" to bob, "reason" to "wrong amount"))
        assertThat(rejected.statusCode).isEqualTo(HTTP_OK)
        assertThat(rejected.jsonPath().getString("status")).isEqualTo("REJECTED")
        assertThat(claim(id).statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(outboxCount(id, "APPROVAL_REJECTED")).isEqualTo(1)
    }

    @Test
    fun `an unreadable acting-for register answers 503, not 500`() {
        mandateSeam.delegate = object : MandateDirectory by register {
            override suspend fun actingFor(humanPartyId: UUID): List<ActingForEntity> =
                throw MandateDirectoryUnavailableException("acting-for could not be read")
        }
        RestAssured.given().get("/api/v1/parties/$bob/approval-requests/pending")
            .then().statusCode(HTTP_UNAVAILABLE)
    }

    @Test
    fun `a SOLE register derives a one-signature policy`() {
        register.sole(entity, alice, bob)
        val policy = policy()
        assertThat(policy.getBoolean("isDerivedFromRegister")).isTrue()
        assertThat(policy.getInt("version")).isZero()
        assertThat(evaluate().getInt("required")).isEqualTo(1)
    }

    // ------------------------------------------------------------------ recurring outflows (#10281)

    @Test
    fun `a JOINT representative cannot set up a standing order alone - held, co-signed, released once`() {
        register.joint(entity, 2, alice, bob)
        val created = createRecurring(alice, standingOrderBody(alice, sca.initiator(alice)))
        assertThat(created.getString("kind")).isEqualTo("STANDING_ORDER")
        assertThat(created.getString("status")).isEqualTo("PENDING")
        assertThat(created.getInt("required")).isEqualTo(2)
        assertThat(created.getInt("collected")).isEqualTo(1)
        val id = UUID.fromString(created.getString("id"))
        val requested = JsonPath(outboxPayload(id, "APPROVAL_REQUESTED"))
        assertThat(requested.getString("kind")).isEqualTo("STANDING_ORDER")
        assertThat(requested.getString("amount")).isEqualTo("1500.00")

        // Not releasable before the second signature.
        assertThat(claim(id).jsonPath().getString("code")).isEqualTo("NOT_APPROVED")
        // The initiator never counts twice.
        val self = sign(id, alice, sca.approval(alice, id, created.getString("payloadSha256")))
        assertThat(self.jsonPath().getString("code")).isEqualTo("ALREADY_SIGNED")

        val signed = sign(id, bob, sca.approval(bob, id, created.getString("payloadSha256")))
        assertThat(signed.jsonPath().getString("status")).isEqualTo("APPROVED")
        // Linked exactly like a payment: sca-service's literal is ...|1500.00|CZK|<IBAN>.
        val link = sca.links.last()
        assertThat(link.amount?.amount?.toPlainString()).isEqualTo("1500.00")
        assertThat(link.amount?.currency).isEqualTo("CZK")
        assertThat(link.creditorIban).isEqualTo(CREDITOR)
        val first = claim(id)
        assertThat(first.statusCode).isEqualTo(HTTP_OK)
        assertThat(first.jsonPath().getLong("payload.railRequest.amountMinorUnits")).isEqualTo(SO_MINOR)
        val second = claim(id)
        assertThat(second.statusCode).isEqualTo(HTTP_CONFLICT)
        assertThat(second.jsonPath().getString("code")).isEqualTo("ALREADY_CLAIMED")
    }

    @Test
    fun `a standing order is banded by its per-execution amount and never shortcut by a trusted payee`() {
        register.joint(entity, 2, alice, bob)
        seedPolicy(
            """[{"maxAmount":{"amount":"1000","currency":"CZK"},"currency":"CZK","requiredSignatures":1},
               {"requiredSignatures":2}]""",
        )
        trustPayee(CREDITOR)
        assertThat(evaluate().getBoolean("trusted")).describedAs("a payment to it IS shortcut").isTrue()

        val small = evaluateKind("STANDING_ORDER", "900.00")
        assertThat(small.getInt("required")).isEqualTo(1)
        val large = evaluateKind("STANDING_ORDER", "1500.00")
        assertThat(large.getInt("required")).isEqualTo(2)
        assertThat(large.getBoolean("trusted")).isFalse()
    }

    @Test
    fun `an SDD mandate without a maximum takes the strictest rule, and its co-signature links no amount`() {
        register.joint(entity, 2, alice, bob)
        seedPolicy(
            """[{"maxAmount":{"amount":"1000000","currency":"CZK"},"currency":"CZK","requiredSignatures":1},
               {"requiredSignatures":2}]""",
        )
        assertThat(evaluateKind("SDD_MANDATE", null).getInt("required")).isEqualTo(2)

        val created = createRecurring(alice, sddBody(alice, sca.initiator(alice)))
        assertThat(created.getString("kind")).isEqualTo("SDD_MANDATE")
        assertThat(created.getInt("required")).isEqualTo(2)
        val id = UUID.fromString(created.getString("id"))
        val summary = JsonPath(outboxPayload(id, "APPROVAL_REQUESTED"))
        assertThat(summary.getString("kind")).isEqualTo("SDD_MANDATE")
        assertThat(summary.getString("amount")).isNull()

        val signed = sign(id, bob, sca.approval(bob, id, created.getString("payloadSha256")))
        assertThat(signed.jsonPath().getString("status")).isEqualTo("APPROVED")
        assertThat(sca.links.last().amount).describedAs("no amount to link").isNull()
        assertThat(sca.links.last().creditorIban).isNull()
        assertThat(claim(id).jsonPath().getString("payload.railRequest.umr")).isEqualTo("UMR-TEST0001")
    }

    @Test
    fun `an unknown or administrative kind cannot be created as a held instruction`() {
        register.joint(entity, 2, alice, bob)
        val body = standingOrderBody(alice, sca.initiator(alice)).toMutableMap()
        body["kind"] = "POLICY_CHANGE"
        assertThat(post("/approval-requests", body).statusCode).isEqualTo(HTTP_BAD_REQUEST)
    }

    @Test
    fun `an instruction whose rail request states something else is refused before any authentication is read`() {
        register.joint(entity, 2, alice, bob)
        val challenge = sca.initiator(alice)
        val payment = paymentBody(alice, challenge)
        val order = standingOrderBody(alice, challenge)
        val otherRail = mapOf("creditorAccountNumber" to "2000145399")
        listOf(
            withRail(payment, otherRail),
            withRail(order, mapOf("amountMinorUnits" to SO_MINOR + 1)),
            withRail(sddBody(alice, challenge), mapOf("umr" to "UMR-OTHER")),
            order + ("kind" to "PAYMENT"),
        ).forEach { assertThat(post("/approval-requests", it).statusCode).`as`("$it").isEqualTo(HTTP_BAD_REQUEST) }
        assertThat(sca.initiatorLinks).doesNotContainKey(challenge)
    }

    // ------------------------------------------------------------------ helpers

    private fun withRail(body: Map<String, Any?>, change: Map<String, Any?>): Map<String, Any?> {
        val payload = body.getValue("payload") as Map<*, *>
        return body + ("payload" to payload + ("railRequest" to (payload["railRequest"] as Map<*, *>) + change))
    }

    private fun standingOrderBody(initiator: UUID, challenge: UUID) = mapOf(
        "kind" to "STANDING_ORDER",
        "initiatorSignature" to mapOf("partyId" to initiator, "scaChallengeId" to challenge),
        "payload" to mapOf(
            "rail" to "STANDING_ORDER",
            "amount" to "1500.00",
            "currency" to "CZK",
            "creditorIban" to CREDITOR,
            "creditorName" to "Pronajímatel",
            "frequency" to "MONTHLY",
            "debtorAccountId" to DEBTOR,
            "railRequest" to mapOf(
                "debitAccountId" to DEBTOR,
                "amountMinorUnits" to SO_MINOR,
                "currency" to "CZK",
                "creditorIban" to CREDITOR,
            ),
        ),
    )

    private fun sddBody(initiator: UUID, challenge: UUID) = mapOf(
        "kind" to "SDD_MANDATE",
        "initiatorSignature" to mapOf("partyId" to initiator, "scaChallengeId" to challenge),
        "payload" to mapOf(
            "rail" to "SDD_MANDATE",
            "creditorName" to "Energie a.s.",
            "creditorIdentifier" to "CZ12ZZZ12345678",
            "mandateReference" to "UMR-TEST0001",
            "debtorAccountId" to DEBTOR,
            "railRequest" to mapOf(
                "accountId" to DEBTOR,
                "umr" to "UMR-TEST0001",
                "creditorIdentifier" to "CZ12ZZZ12345678",
            ),
        ),
    )

    private fun createRecurring(initiator: UUID, body: Map<String, Any?>): JsonPath {
        val response = post("/approval-requests", body)
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(HTTP_CREATED)
        assertThat(response.jsonPath().getString("initiatorPartyId")).isEqualTo(initiator.toString())
        return response.jsonPath()
    }

    private fun evaluateKind(kind: String, amount: String?): JsonPath = post(
        "/signing/evaluate",
        buildMap {
            put("kind", kind)
            put("rail", kind)
            amount?.let {
                put("amount", it)
                put("currency", "CZK")
            }
            if (kind != "SDD_MANDATE") put("creditorIban", CREDITOR)
        },
    ).then().statusCode(HTTP_OK).extract().jsonPath()

    private fun trustPayee(iban: String) = jdbc().use { c ->
        c.prepareStatement(
            "insert into trusted_payees (id, entity_party_id, iban, name, status, added_at, added_by_approval_id) " +
                "values (?, ?, ?, 'Pronajímatel', 'ACTIVE', now(), ?)",
        ).use {
            it.setObject(1, UUID.randomUUID())
            it.setObject(2, entity)
            it.setString(3, iban)
            it.setObject(4, UUID.randomUUID())
            it.executeUpdate()
        }
    }

    /** Exactly the body customer-edge (#10314) sends. */
    private fun paymentBody(
        initiator: UUID,
        challenge: UUID,
        expiresInSeconds: Long? = null,
        amount: String = "120000.00",
    ) = buildMap<String, Any?> {
        put("kind", "PAYMENT")
        put("initiatorSignature", mapOf("partyId" to initiator, "scaChallengeId" to challenge))
        put(
            "payload",
            mapOf(
                "rail" to "DOMESTIC",
                "amount" to amount,
                "currency" to "CZK",
                "creditorIban" to CREDITOR,
                "creditorName" to "Dodavatel s.r.o.",
                "reference" to "INV-2026-09",
                "debtorAccountId" to DEBTOR,
                "railRequest" to mapOf(
                    "debtorAccountId" to DEBTOR,
                    "amount" to amount,
                    "currency" to "CZK",
                    "creditorAccountNumber" to "19-2000145399",
                    "creditorBankCode" to "0800",
                ),
            ),
        )
        expiresInSeconds?.let { put("expiresInSeconds", it) }
    }

    private fun createPayment(initiator: UUID, expiresInSeconds: Long? = null): JsonPath {
        val response = post("/approval-requests", paymentBody(initiator, sca.initiator(initiator), expiresInSeconds))
        assertThat(response.statusCode).describedAs(response.body.asString()).isEqualTo(HTTP_CREATED)
        return response.jsonPath()
    }

    private fun sign(id: UUID, party: UUID, challenge: UUID) =
        post("/approval-requests/$id/signatures", mapOf("partyId" to party, "scaChallengeId" to challenge))

    private fun claim(id: UUID) = RestAssured.given().contentType(ContentType.JSON)
        .post("/api/v1/entities/$entity/approval-requests/$id/release-claim")

    private fun get(id: UUID): JsonPath = RestAssured.given().get(
        "/api/v1/entities/$entity/approval-requests/$id",
    ).then().statusCode(HTTP_OK).extract().jsonPath()

    private fun policy(): JsonPath = RestAssured.given().get(
        "/api/v1/entities/$entity/signing-policy",
    ).then().statusCode(HTTP_OK).extract().jsonPath()

    private fun evaluate(): JsonPath = post(
        "/signing/evaluate",
        mapOf(
            "amount" to "120000.00",
            "currency" to "CZK",
            "creditorIban" to "CZ6508000000192000145399",
            "rail" to "DOMESTIC",
        ),
    ).then().statusCode(HTTP_OK).extract().jsonPath()

    private fun post(path: String, body: Any) = RestAssured.given().contentType(ContentType.JSON).body(body)
        .post("/api/v1/entities/$entity$path")

    private fun jdbc() = DriverManager.getConnection(
        ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
        "openbank",
        "openbank_secret",
    )

    private fun seedPolicy(rulesJson: String) = jdbc().use { c ->
        c.prepareStatement(
            "insert into signing_policies (entity_party_id, version, rules_json, updated_at) values (?, 1, ?, now())",
        ).use {
            it.setObject(1, entity)
            it.setString(2, rulesJson.replace(Regex("\\s+"), ""))
            it.executeUpdate()
        }
    }

    private fun outboxCount(id: UUID, type: String): Int = jdbc().use { c ->
        c.prepareStatement("select count(*) from delegation_outbox where aggregate_id = ? and event_type = ?").use {
            it.setObject(1, id)
            it.setString(2, type)
            it.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun outboxPayload(id: UUID, type: String): String = jdbc().use { c ->
        c.prepareStatement("select payload from delegation_outbox where aggregate_id = ? and event_type = ?").use {
            it.setObject(1, id)
            it.setString(2, type)
            it.executeQuery().use { rs ->
                assertThat(rs.next()).describedAs("$type outbox row").isTrue()
                rs.getString(1)
            }
        }
    }

    private fun recipientsOf(payload: String): List<String> = JsonPath(payload).getList("recipientPartyIds")

    private companion object {
        const val CREDITOR = "CZ6508000000192000145399"
        const val DEBTOR = "d1575900-0000-4000-8000-000000000001"
        const val HTTP_OK = 200
        const val HTTP_CREATED = 201
        const val HTTP_ACCEPTED = 202
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_FORBIDDEN = 403
        const val SO_MINOR = 150_000L
        const val HTTP_CONFLICT = 409
        const val HTTP_UNAVAILABLE = 503
        const val SHA_LENGTH = 64
        const val RACERS = 8
        const val BARRIER_SECONDS = 10L
        const val CALL_SECONDS = 30L
        const val EXPIRY_WAIT_MILLIS = 1_500L
    }
}

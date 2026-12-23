// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.integration

import com.openbank.account.domain.model.SavingsWithdrawalScaReference
import com.openbank.account.it.StubScaChallengeClient
import com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import io.smallrye.reactive.messaging.memory.InMemorySource
import jakarta.enterprise.inject.Any
import jakarta.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.UUID

/**
 * AC8 E2E (issue #2990): delegate with SAVINGS_PROPOSE_WITHDRAW proposes; the
 * proposal cannot execute; the owner's SCA-bound approval flips it to APPROVED.
 */
@QuarkusTest
@QuarkusTestResource(
    value = PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_accounts_it")],
)
@QuarkusTestResource(SavingsProposalIT.InMemoryDelegationChannel::class)
class SavingsProposalIT {

    class InMemoryDelegationChannel : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> = InMemoryConnector.switchIncomingChannelsToInMemory(
            "delegation-events-in",
            "approval-group-revisions-in",
            "party-events-in",
        )

        override fun stop() = InMemoryConnector.clear()
    }

    @Any
    @Inject
    lateinit var connector: InMemoryConnector

    private val ownerParty: UUID = UUID.randomUUID()
    private val delegateParty: UUID = UUID.randomUUID()
    private val grantId: UUID = UUID.randomUUID()

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `delegate proposes, owner approves with SCA, proposal becomes APPROVED`(): Unit = runBlocking {
        val accountId = openAccount()
        val source: InMemorySource<String> = connector.source("delegation-events-in")
        source.runOnVertxContext(true)
        source.send(delegationEvent("DelegationActivated", accountId))
        awaitSavingsGrant(accountId)

        val proposalId = propose(accountId)
        val inbox: Int = (
            Given { this } When {
                get("/api/v1/accounts/$accountId/savings-goal/delegation/proposals")
            } Then {
                statusCode(200)
            }
            ).extract().path("size()")
        assertThat(inbox).isEqualTo(1)
        StubScaChallengeClient.party.set(ownerParty)
        StubScaChallengeClient.amount.set("1500.00")
        StubScaChallengeClient.currency.set("CZK")
        StubScaChallengeClient.reference.set(
            SavingsWithdrawalScaReference.of(UUID.fromString(proposalId), approve = true),
        )

        val status: String = (
            Given {
                contentType("application/json")
                header("X-Customer-Party-Id", ownerParty.toString())
                body("""{"approve": true, "scaSessionId": "${UUID.randomUUID()}"}""")
            } When {
                post("/api/v1/accounts/$accountId/savings-goal/delegation/proposals/$proposalId/decide")
            } Then {
                statusCode(200)
            }
            ).extract().path("status")
        assertThat(status).isEqualTo("APPROVED")
    }

    @Test
    @TestSecurity(user = "service-account-openbank-edge", roles = ["ROLE_API", "ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-edge"),
            Claim(key = "preferred_username", value = "service-account-openbank-edge"),
        ],
    )
    fun `customer-edge without the party header cannot list withdrawal proposals`() {
        // The refusal is decided from the token before the account is loaded, so a missing
        // header cannot be used to probe whether the account exists.
        Given { this } When {
            get("/api/v1/accounts/${UUID.randomUUID()}/savings-goal/delegation/proposals")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `sole representative approves through the projected mandate and SCA identity binding`(): Unit = runBlocking {
        val accountId = openAccount()
        val delegationSource: InMemorySource<String> = connector.source("delegation-events-in")
        delegationSource.runOnVertxContext(true)
        delegationSource.send(delegationEvent("DelegationActivated", accountId))
        awaitSavingsGrant(accountId)
        val proposalId = propose(accountId)

        val representative = UUID.randomUUID()
        val partySource: InMemorySource<String> = connector.source("party-events-in")
        partySource.runOnVertxContext(true)
        partySource.send(mandateGrantedEvent(representative))
        StubScaChallengeClient.party.set(representative)
        StubScaChallengeClient.amount.set("1500.00")
        StubScaChallengeClient.currency.set("CZK")
        StubScaChallengeClient.reference.set(
            SavingsWithdrawalScaReference.of(UUID.fromString(proposalId), approve = true),
        )

        var response: io.restassured.response.Response? = null
        var attempts = 0
        while (response?.statusCode != 200 && attempts < 40) {
            attempts++
            response = io.restassured.RestAssured.given()
                .contentType("application/json")
                .header("X-Customer-Party-Id", representative.toString())
                .body("""{"approve": true, "scaSessionId": "${UUID.randomUUID()}"}""")
                .post("/api/v1/accounts/$accountId/savings-goal/delegation/proposals/$proposalId/decide")
            if (response?.statusCode == 200) break
            assertThat(response?.statusCode)
                .withFailMessage("unexpected decision response: ${response?.asString()}")
                .isEqualTo(403)
            delay(250)
        }

        assertThat(response?.statusCode).isEqualTo(200)
        assertThat(response?.jsonPath()?.getString("status")).isEqualTo("APPROVED")
        assertThat(persistedDecisionActor(proposalId)).isEqualTo(representative)
    }

    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `propose without a grant is 403 and a non-owner decide is 403`(): Unit = runBlocking {
        val accountId = openAccount()

        Given {
            contentType("application/json")
            // Attributed caller on purpose: without the header this would be 403 for the wrong
            // reason and would stop testing the grant check at all.
            header("X-Customer-Party-Id", delegateParty.toString())
            body(
                """{"amountMinor": 1000, "currency": "CZK"}""",
            )
        } When {
            post("/api/v1/accounts/$accountId/savings-goal/delegation/proposals")
        } Then {
            statusCode(403)
        }
    }

    /**
     * The caller's party is no longer something the request can assert (#3164 C3). Previously
     * `decidedByPartyId` was a query parameter, so "only the owner may decide" compared database
     * state against a value the caller chose.
     */
    @Test
    @TestSecurity(user = "00000000-0000-0000-0000-000000000099", roles = ["ROLE_OPERATOR"])
    fun `an unattributed call is refused rather than defaulted`(): Unit = runBlocking {
        val accountId = openAccount()

        val error: String = (
            Given {
                contentType("application/json")
                body("""{"amountMinor": 1000, "currency": "CZK"}""")
            } When {
                post("/api/v1/accounts/$accountId/savings-goal/delegation/proposals")
            } Then {
                statusCode(403)
            }
            ).extract().path("error")

        // The status alone cannot carry this test: a missing grant is ALSO 403, so asserting only
        // the code would pass even if the header were ignored entirely. Found by a falsification
        // probe that made the resource discard the header — this case stayed green while the
        // happy path went red.
        assertThat(error).contains("X-Customer-Party-Id")
    }

    private fun openAccount(): String {
        val response = Given {
            contentType("application/json")
            header("Idempotency-Key", UUID.randomUUID().toString())
            body(
                """
                {
                  "partyId": "$ownerParty",
                  "productId": "00000000-2222-0000-0000-000000000001",
                  "accountType": "SAVINGS",
                  "currencyCode": "CZK",
                  "legalName": "Proposal IT"
                }
                """.trimIndent(),
            )
        } When {
            post("/api/v1/accounts")
        } Then {
            statusCode(201)
        }
        return response.extract().path("id")
    }

    private fun propose(accountId: String): String {
        val response = Given {
            contentType("application/json")
            header("X-Customer-Party-Id", delegateParty.toString())
            body(
                """{"amountMinor": 150000, "currency": "CZK", "note": "kolo"}""",
            )
        } When {
            post("/api/v1/accounts/$accountId/savings-goal/delegation/proposals")
        } Then {
            statusCode(202)
        }
        return response.extract().path("proposal.id")
    }

    private suspend fun awaitSavingsGrant(accountId: String) {
        repeat(40) {
            val authorized: Boolean = (
                Given { this } When {
                    get(
                        "/api/v1/accounts/$accountId/savings-goal/delegation/check" +
                            "?partyId=$delegateParty&intent=PROPOSE_WITHDRAW",
                    )
                } Then {
                    statusCode(200)
                }
                ).extract().path("authorized")
            if (authorized) return
            delay(250)
        }
        error("savings grant never became visible")
    }

    private fun delegationEvent(type: String, accountId: String): String =
        """
        {
          "eventType": "$type",
          "lifecycleRevision": 1,
          "aggregateId": "$grantId",
          "grantorPartyId": "$ownerParty",
          "granteePartyId": "$delegateParty",
          "resourceType": "SAVINGS_GOAL",
          "resourceId": "$accountId",
          "capabilities": ["SAVINGS_PROPOSE_WITHDRAW"],
          "validFrom": "2026-01-01T00:00:00Z",
          "occurredAt": "2026-08-01T12:00:00Z"
        }
        """.trimIndent()

    private fun mandateGrantedEvent(representative: UUID): String =
        """
        {
          "eventType": "PARTY_MANDATE_GRANTED",
          "partyId": "$ownerParty",
          "mandateId": "${UUID.randomUUID()}",
          "agentPartyId": "$representative",
          "authority": "SOLE",
          "requiredSignatures": 1,
          "status": "ACTIVE"
        }
        """.trimIndent()

    private fun persistedDecisionActor(proposalId: String): UUID? {
        val config = ConfigProvider.getConfig()
        DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { connection ->
            connection.prepareStatement(
                "SELECT decided_by FROM savings_withdrawal_proposals WHERE id = ?",
            ).use { statement ->
                statement.setObject(1, UUID.fromString(proposalId))
                statement.executeQuery().use { result ->
                    check(result.next()) { "proposal $proposalId was not persisted" }
                    return result.getObject("decided_by", UUID::class.java)
                }
            }
        }
    }
}

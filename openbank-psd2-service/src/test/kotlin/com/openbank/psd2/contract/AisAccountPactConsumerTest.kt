// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.contract

import au.com.dius.pact.consumer.MockServer
import au.com.dius.pact.consumer.dsl.LambdaDsl.newJsonBody
import au.com.dius.pact.consumer.dsl.PactDslWithProvider
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt
import au.com.dius.pact.consumer.junit5.PactTestFor
import au.com.dius.pact.core.model.PactSpecVersion
import au.com.dius.pact.core.model.RequestResponsePact
import au.com.dius.pact.core.model.annotations.Pact
import com.openbank.clients.account.AccountHttpException
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import com.openbank.psd2.infrastructure.client.AccountServiceGateway
import com.openbank.psd2.infrastructure.client.AccountServiceRestClient
import com.openbank.psd2.infrastructure.client.RestAccountServiceClient
import io.quarkus.rest.client.reactive.QuarkusRestClientBuilder
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.net.URI
import java.util.UUID

/**
 * Consumer-driven contract for the account and balance reads behind AIS (#15016). The generated DTOs
 * bind every field nullable, so a renamed `partyId`, `accountNumber` or `currentBalance` would reach
 * the adapter as null; the pact pins them. Requests go through the production client and adapter;
 * the expected paths are LITERALS. Provider states are ones account-service already seeds.
 */
@QuarkusTest
@TestProfile(NoPersistencePactProfile::class)
@ExtendWith(PactConsumerTestExt::class)
@PactTestFor(providerName = "openbank-account-service", pactVersion = PactSpecVersion.V3)
class AisAccountPactConsumerTest {

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountByIbanPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("GET a consented account by its IBAN")
        .path("/api/v1/accounts/iban/$IBAN")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(accountBody())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun accountByIdPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("an account owned by a known party exists")
        .uponReceiving("GET a consented account by its id")
        .path("/api/v1/accounts/$ACCOUNT_ID")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(accountBody())
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun balancePact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("a CZK balance exists for the pact account")
        .uponReceiving("GET the booked and available balance of a consented account")
        .path("/api/v1/accounts/$ACCOUNT_ID/balance")
        .method("GET")
        .willRespondWith()
        .status(200)
        .headers(mapOf("Content-Type" to "application/json"))
        .body(
            newJsonBody { o ->
                o.decimalType("currentBalance", 0.0)
                o.decimalType("availableBalance", 0.0)
                o.stringValue("currencyCode", "CZK")
            }.build(),
        )
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unknownIbanPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no account exists for the IBAN")
        .uponReceiving("GET an account by an IBAN the bank does not hold")
        .path("/api/v1/accounts/iban/$UNKNOWN_IBAN")
        .method("GET")
        .willRespondWith()
        .status(404)
        .toPact()

    @Pact(consumer = CONSUMER, provider = PROVIDER)
    fun unauthenticatedPact(builder: PactDslWithProvider): RequestResponsePact = builder
        .given("no valid M2M identity is presented")
        .uponReceiving("GET a consented account's balance with a missing or expired token")
        .path("/api/v1/accounts/$ACCOUNT_ID/balance")
        .method("GET")
        .willRespondWith()
        .status(401)
        .toPact()

    @Test
    @PactTestFor(pactMethod = "unknownIbanPact")
    fun `an unknown IBAN is no account`(mockServer: MockServer) {
        assertThat(withAdapter(mockServer) { it.findByIban(UNKNOWN_IBAN) }).isNull()
    }

    @Test
    @PactTestFor(pactMethod = "unauthenticatedPact")
    fun `a refused balance read is a failure and never an empty balance`(mockServer: MockServer) {
        assertThatThrownBy { withAdapter(mockServer) { it.getBalances(UUID.fromString(ACCOUNT_ID)) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
            // The provider's own 401, not a connection or token failure on the way to it.
            .satisfies({ e -> assertThat(httpStatusBehind(e)).isEqualTo(401) })
    }

    @Test
    @PactTestFor(pactMethod = "accountByIbanPact")
    fun `an account is found by IBAN with its owner`(mockServer: MockServer) {
        val account = withAdapter(mockServer) { it.findByIban(IBAN) }

        assertThat(account?.id).isEqualTo(UUID.fromString(ACCOUNT_ID))
        assertThat(account?.partyId).isEqualTo(OWNER_ID)
        assertThat(account?.open).isTrue()
    }

    @Test
    @PactTestFor(pactMethod = "accountByIdPact")
    fun `an account is found by id with its IBAN`(mockServer: MockServer) {
        val account = withAdapter(mockServer) { it.findById(UUID.fromString(ACCOUNT_ID)) }

        assertThat(account?.iban).isEqualTo(IBAN)
        assertThat(account?.partyId).isEqualTo(OWNER_ID)
    }

    @Test
    @PactTestFor(pactMethod = "balancePact")
    fun `a balance binds with both amounts`(mockServer: MockServer) {
        val balances = withAdapter(mockServer) { it.getBalances(UUID.fromString(ACCOUNT_ID)) }

        assertThat(balances.map { it.balanceType }).containsExactly("interimBooked", "interimAvailable")
    }

    private fun httpStatusBehind(e: Throwable): Int? =
        generateSequence(e) { it.cause }.filterIsInstance<AccountHttpException>().firstOrNull()?.status

    private fun accountBody() = newJsonBody { o ->
        o.uuid("id", UUID.fromString(ACCOUNT_ID))
        o.stringValue("accountNumber", IBAN)
        o.uuid("partyId", UUID.fromString(OWNER_ID))
        o.stringValue("currencyCode", "CZK")
        o.stringType("accountType", "CURRENT")
        o.stringValue("status", "ACTIVE")
        o.`object`("standing") { it.booleanValue("mayDebit", true) }
    }.build()

    private fun <T> withAdapter(mockServer: MockServer, call: suspend (RestAccountServiceClient) -> T): T {
        val api = QuarkusRestClientBuilder.newBuilder()
            .baseUri(URI.create(mockServer.getUrl()))
            .build(AccountServiceRestClient::class.java)
        return try {
            runBlocking { call(RestAccountServiceClient(AccountServiceGateway(api))) }
        } finally {
            (api as AutoCloseable).close()
        }
    }

    private companion object {
        const val CONSUMER = "openbank-psd2-service"
        const val PROVIDER = "openbank-account-service"

        /** AccountPactFolderProviderVerificationTest's seeded account. */
        const val ACCOUNT_ID = "11111111-2222-4333-8444-555555555555"
        const val OWNER_ID = "66666666-7777-4888-8999-aaaaaaaaaaaa"
        const val IBAN = "CZ6508000000192000145399"
        const val UNKNOWN_IBAN = "CZ6508000000192000145981"
    }
}

class NoPersistencePactProfile : QuarkusTestProfile {
    override fun getConfigOverrides(): Map<String, String> = mapOf(
        "quarkus.flyway.migrate-at-start" to "false",
        // No token endpoint here: a disabled client lets the request through without a bearer.
        "quarkus.oidc-client.m2m.client-enabled" to "false",
    )
}

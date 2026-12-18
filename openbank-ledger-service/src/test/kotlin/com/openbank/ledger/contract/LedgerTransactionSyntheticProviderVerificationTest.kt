// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.ledger.contract

import au.com.dius.pact.core.model.Pact
import au.com.dius.pact.core.model.SynchronousRequestResponse
import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactLoader
import au.com.dius.pact.provider.junitsupport.loader.PactSource
import au.com.dius.pact.provider.junitsupport.loader.PactUrlLoader
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.ledger.it.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource
import au.com.dius.pact.core.model.PactSource as ModelPactSource

private const val PROVIDER = "openbank-ledger-service"
private const val TRANSACTION_PRINCIPAL = "service-account-openbank-transaction"
private const val CHART_STATE = "the standard chart of accounts is seeded"
private const val ORDINARY_PATH = "/api/v1/journals"
private const val SYNTHETIC_PATH = "/api/v1/journals/synthetic"
private const val ORDINARY_ID = "11111111-1111-1111-1111-111111111111"
private const val SYNTHETIC_ID = "94444444-5555-4666-8777-88888888888b"

/** Verifies the pinned local Pact against real Ledger HTTP and PostgreSQL without Broker publication. */
@QuarkusTest
@QuarkusTestResource(value = PostgresRedpandaTestResource::class, restrictToAnnotatedClass = true)
@TestProfile(LedgerTransactionSyntheticProviderVerificationTest.TrustedTransactionProfile::class)
@TestSecurity(user = TRANSACTION_PRINCIPAL, roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-transaction"),
        Claim(key = "preferred_username", value = TRANSACTION_PRINCIPAL),
        Claim(key = "sub", value = "transaction-synthetic-pact"),
    ],
)
@Provider(PROVIDER)
@PactSource(TransactionSyntheticSnapshotLoader::class)
@EnabledIfSystemProperty(named = "transaction.synthetic.pact.enabled", matches = "true")
class LedgerTransactionSyntheticProviderVerificationTest {
    class TrustedTransactionProfile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.synthetic.trusted-principals" to TRANSACTION_PRINCIPAL,
            "quarkus.otel.sdk.disabled" to "true",
            "quarkus.scheduler.enabled" to "false",
            "openbank.outbox.dispatch-enabled" to "false",
        )
    }

    @Inject lateinit var dataSource: DataSource

    @Inject lateinit var testIdentityAssociation: TestIdentityAssociation

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @BeforeEach
    fun configureTarget(context: PactVerificationContext) {
        context.target = HttpTestTarget("localhost", testPort.toInt())
        context.addStateChangeHandlers(this)
    }

    @State(CHART_STATE)
    fun seededChart() = Unit // The Ledger Flyway migrations seed the actual chart.

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPact(context: PactVerificationContext) {
        val request = (context.interaction as SynchronousRequestResponse).request
        val synthetic = request.path == SYNTHETIC_PATH
        if (synthetic) {
            val transactionIdentity = requireNotNull(testIdentityAssociation.testIdentity)
            testIdentityAssociation.setTestIdentity(null)
            try {
                given().port(testPort.toInt()).contentType("application/json")
                    .header("x-openbank-synthetic", "true")
                    .body(request.body.valueAsString())
                    .post(SYNTHETIC_PATH)
                    .then().statusCode(401)
            } finally {
                testIdentityAssociation.setTestIdentity(transactionIdentity)
            }
        }
        context.verifyInteraction()
        dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT synthetic FROM journal_entries WHERE transaction_id = ?").use { query ->
                query.setObject(1, UUID.fromString(if (synthetic) SYNTHETIC_ID else ORDINARY_ID))
                query.executeQuery().use { rows ->
                    assertThat(rows.next()).isTrue()
                    assertThat(rows.getBoolean("synthetic")).isEqualTo(synthetic)
                    assertThat(rows.next()).isFalse()
                }
            }
        }
    }
}

/** Pact requires a reflective Class constructor. Load only the exact, digest-checked local bytes. */
@Suppress("UnusedPrivateProperty")
class TransactionSyntheticSnapshotLoader(testClass: Class<*>) : PactLoader {
    private lateinit var delegate: PactUrlLoader

    override fun description(): String = "approved Transaction synthetic journal local snapshot"

    override fun load(providerName: String): List<Pact> {
        require(providerName == PROVIDER)
        require(System.getProperty("pact.verifier.publishResults") == "false")
        val file = Path.of(requireNotNull(System.getProperty("transaction.synthetic.pact.file")))
        val expected = requireNotNull(System.getProperty("transaction.synthetic.pact.sha256"))
        require(Regex("[a-f0-9]{64}").matches(expected))
        require(Files.isRegularFile(file) && !Files.isSymbolicLink(file) && Files.size(file) in 1..1_048_576)
        val bytes = Files.readAllBytes(file)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        require(digest == expected) { "Transaction Pact snapshot digest mismatch" }

        val document = ObjectMapper().readTree(bytes)
        require(document.path("consumer").path("name").asText() == "openbank-transaction-service")
        require(document.path("provider").path("name").asText() == PROVIDER)
        val interactions = document.path("interactions")
        require(interactions.isArray && interactions.size() == 2)
        val requests = interactions.associateBy { it.path("request").path("path").asText() }
        require(requests.keys == setOf(ORDINARY_PATH, SYNTHETIC_PATH))
        for ((path, interaction) in requests) {
            val synthetic = path == SYNTHETIC_PATH
            val request = interaction.path("request")
            require(request.path("method").asText() == "POST")
            val transactionId = if (synthetic) SYNTHETIC_ID else ORDINARY_ID
            require(request.path("body").path("transactionId").asText() == transactionId)
            require(interaction.path("response").path("status").asInt() == 201)
            val state = interaction.path("providerStates")
            require(state.isArray && state.size() == 1)
            require(state[0].path("name").asText() == CHART_STATE)
        }

        val snapshot = Files.createTempFile("verified-transaction-synthetic-", ".json")
        snapshot.toFile().deleteOnExit()
        Files.write(snapshot, bytes)
        delegate = PactUrlLoader(arrayOf(snapshot.toUri().toString()))
        return delegate.load(providerName).also { pacts ->
            require(pacts.size == 1 && pacts.single().interactions.size == 2)
        }
    }

    override fun getPactSource(): ModelPactSource = delegate.pactSource
}

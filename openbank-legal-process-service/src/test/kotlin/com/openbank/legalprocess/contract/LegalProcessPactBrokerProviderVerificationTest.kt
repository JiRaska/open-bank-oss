// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.contract

import au.com.dius.pact.provider.junit5.HttpTestTarget
import au.com.dius.pact.provider.junit5.PactVerificationContext
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider
import au.com.dius.pact.provider.junitsupport.IgnoreNoPactsToVerify
import au.com.dius.pact.provider.junitsupport.Provider
import au.com.dius.pact.provider.junitsupport.State
import au.com.dius.pact.provider.junitsupport.loader.PactBroker
import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.LegalInboxDatabase
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import com.openbank.legalprocess.TestPki
import com.openbank.legalprocess.isds.IsdsImport
import com.openbank.legalprocess.isds.IsdsSignatureVerifier
import com.openbank.legalprocess.isds.IsdsSoapDownloads
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestIdentityAssociation
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestTemplate
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.extension.ExtendWith
import java.util.UUID
import javax.sql.DataSource

/** Publishes the same real-route verification to the broker on main; PRs use the folder replay. */
@QuarkusTest
@QuarkusTestResource(
    value = LegalInboxDatabase::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "openbank_legal_process_pact")],
)
@TestSecurity(user = "service-account-openbank-account", roles = ["ROLE_API"])
@OidcSecurity(
    claims = [
        Claim(key = "azp", value = "openbank-account"),
        Claim(key = "preferred_username", value = "service-account-openbank-account"),
        Claim(key = "client_id", value = "openbank-account"),
        Claim(key = "sub", value = "service-account-openbank-account"),
    ],
)
@Provider("openbank-legal-process-service")
@PactBroker(enablePendingPacts = "true")
@IgnoreNoPactsToVerify(ignoreIoErrors = "true")
@EnabledIfSystemProperty(named = "pactbroker.url", matches = ".+")
class LegalProcessPactBrokerProviderVerificationTest {
    @Inject
    lateinit var dataSource: DataSource

    @ConfigProperty(name = "quarkus.http.test-port", defaultValue = "8081")
    lateinit var testPort: String

    @Inject
    lateinit var testIdentityAssociation: TestIdentityAssociation

    private val pki = TestPki.shared

    @BeforeEach
    fun configureTarget(context: PactVerificationContext?) {
        context?.target = HttpTestTarget("localhost", testPort.toInt())
        context?.addStateChangeHandlers(this)
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider::class)
    fun verifyPacts(context: PactVerificationContext?) {
        // A caller outside account-service must receive the contract's 403 response.
        val denied = context?.interaction?.providerStates?.any { it.name == LEGAL_NEGATIVE_AUTH_STATE } == true
        testIdentityAssociation.setTestIdentity(callerIdentity(if (denied) "openbank-other" else "openbank-account"))
        context?.verifyInteraction()
    }

    private fun callerIdentity(client: String): QuarkusSecurityIdentity {
        val name = "service-account-$client"
        val jwt = object : JsonWebToken {
            private val claims = mapOf(
                "azp" to client,
                "client_id" to client,
                "preferred_username" to name,
                "sub" to name,
            )

            override fun getName(): String = name
            override fun getClaimNames(): Set<String> = claims.keys
            override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
        }
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
    }

    @State("a signed court notice is attested for the requested debtor")
    fun verifiedCourtNotice() {
        val id = importSignedNotice()
        dataSource.connection.use { db ->
            db.prepareStatement(
                "INSERT INTO legal_inbox_review (receipt_id, extraction_status, sender_reference) " +
                    "VALUES (?, 'DRAFT', 'REF-PACT') ON CONFLICT (receipt_id) DO UPDATE SET " +
                    "extraction_status = EXCLUDED.extraction_status, sender_reference = EXCLUDED.sender_reference",
            ).use { sql ->
                sql.setObject(1, id)
                check(sql.executeUpdate() == 1)
            }
            db.prepareStatement(
                "INSERT INTO legal_court_notice_attestation (receipt_id, debtor_party_id, actor_subject) " +
                    "VALUES (?, ?, 'pact-intake-human')",
            ).use { sql ->
                sql.setObject(1, id)
                sql.setObject(2, DEBTOR)
                check(sql.executeUpdate() == 1)
            }
        }
    }

    @State("the caller is not the account service")
    fun deniedCallerIdentity() = Unit

    @State("no signed court notice is attested for the requested debtor")
    fun noVerifiedCourtNotice() {
        // The consumer queries a distinct, never-imported delivery id; statutory evidence is retained.
    }

    private fun importSignedNotice(): UUID {
        // Reuse retained WORM evidence across broker runs; never delete or overwrite a receipt.
        retainedReceiptId()?.let { return it }
        val source = pki.sign(TestPki.envelope(MESSAGE))
        val delivery = pki.sign(TestPki.deliveryXml(MESSAGE, 4, "2026-03-02T10:00:00+01:00", null))
        val downloads = IsdsSoapDownloads.usingTransport { endpoint, _ ->
            if (endpoint == "dz") {
                TestPki.signedSoap("SignedMessageDownload", source)
            } else {
                TestPki.signedSoap("GetSignedDeliveryInfo", delivery)
            }
        }
        val result = IsdsImport(
            "pact-inbox",
            downloads,
            PostgresLegalDeliveryInbox(dataSource),
            IsdsSignatureVerifier(listOf(pki.ca)),
        ).importMessage(MESSAGE)
        return (result as LegalDeliveryOutcome.Received).receiptId
    }

    private fun retainedReceiptId(): UUID? = dataSource.connection.use { db ->
        db.prepareStatement(
            "SELECT receipt_id FROM legal_delivery_inbox WHERE source_namespace = 'isds:pact-inbox' AND delivery_id = ?",
        ).use { sql ->
            sql.setString(1, MESSAGE)
            val rows = sql.executeQuery()
            if (rows.next()) rows.getObject(1, UUID::class.java) else null
        }
    }

    private companion object {
        const val MESSAGE = "10000001"
        val DEBTOR: UUID = UUID.fromString("b7300000-0000-4000-8000-000000000071")
    }
}

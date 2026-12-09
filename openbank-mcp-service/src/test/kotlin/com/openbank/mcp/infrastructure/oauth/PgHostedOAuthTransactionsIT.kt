// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.oauth

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.security.LocalAesGcmFieldProtector
import com.openbank.mcp.DockerRequirement
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.AuthorizationRequest
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Scope
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.TokenAuthentication
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Vendor
import com.openbank.mcp.infrastructure.oauth.HostedOAuthStart.Companion.digest
import com.openbank.mcp.infrastructure.oauth.PgHostedOAuthTransactions.Kind
import io.mockk.coEvery
import io.mockk.mockk
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.core.Vertx
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import io.vertx.pgclient.PgConnectOptions
import io.vertx.sqlclient.PoolOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.sql.DriverManager
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

class PgHostedOAuthTransactionsIT {
    @Test
    fun `callback and authorization code bind and consume atomically in PostgreSQL`() {
        DockerRequirement.require("PgHostedOAuthTransactionsIT")
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { postgres ->
            postgres.start()
            applyMigrations(postgres)
            runBlocking {
                val vertx = Vertx.vertx()
                val connect = PgConnectOptions()
                    .setHost(postgres.host)
                    .setPort(postgres.firstMappedPort)
                    .setDatabase(postgres.databaseName)
                    .setUser(postgres.username)
                    .setPassword(postgres.password)
                val pool = PgPool.pool(vertx, connect, PoolOptions())
                try {
                    verifyStore(pool)
                    verifyApprovedCallback(
                        pool,
                        checkNotNull(HostedOAuthAdmission.Registrations().find(Vendor.CHATGPT.clientId)),
                    )
                    verifyApprovedCallback(pool, SCOPED, Scope.BALANCE_AND_PROPOSAL)
                    verifyApprovedCallback(
                        pool,
                        SCOPED,
                        consentExpiresAt = Instant.now().truncatedTo(ChronoUnit.SECONDS),
                    )
                    verifyApprovedCallback(
                        pool,
                        SCOPED,
                        Scope.BALANCE_AND_PROPOSAL,
                        signedScope = Scope.BALANCE_AND_PROPOSAL,
                    )
                    verifyApprovedCallback(pool, SCOPED, Scope.BALANCE_AND_PROPOSAL, signedScope = Scope.BALANCE)
                    verifyApprovedCallback(pool, SCOPED, Scope.BALANCE, signedScope = Scope.BALANCE_AND_PROPOSAL)
                    verifyApprovedCallback(pool, SCOPED, Scope.BALANCE_AND_PROPOSAL, independent = true)
                    verifyApprovedCallback(
                        pool,
                        SCOPED,
                        Scope.BALANCE,
                        signedScope = Scope.BALANCE,
                        independent = false,
                    )
                    verifyGrantRotation(pool)
                    verifyProposalRefresh(pool)
                    verifyAbsoluteConsent(pool)
                } finally {
                    pool.close().awaitSuspending()
                    vertx.close().awaitSuspending()
                }
            }
        }
    }

    private fun applyMigrations(postgres: PostgreSQLContainer<*>) {
        val migrations = listOf(
            "V3__hosted_oauth_transactions.sql",
            "V4__hosted_bank_grant_custody.sql",
            "V5__hosted_oauth_vendor_grants.sql",
            "V6__hosted_oauth_client_registration.sql",
            "V7__hosted_oauth_approved_scope.sql",
            "V8__hosted_oauth_absolute_consent.sql",
        )
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { jdbc ->
            jdbc.createStatement().use { statement ->
                migrations.forEach { migration ->
                    val resource = checkNotNull(javaClass.getResource("/db/migration/$migration"))
                    statement.execute(resource.readText())
                }
            }
        }
    }

    private suspend fun verifyGrantRotation(pool: PgPool) = kotlinx.coroutines.coroutineScope {
        val vendor = Vendor.CHATGPT
        val connection = UUID.randomUUID()
        var active = true
        var usable = true
        val store = PgHostedVendorGrants(pool)
        val registrations = HostedOAuthAdmission.Registrations(SCOPED)
        val grants = HostedVendorGrants(
            store,
            { incoming -> registrations.find(incoming.clientId)?.vendor?.takeIf { incoming.proof == "verified" } },
            { id, current -> active && id == vendor && current == connection },
            { id, current -> active && usable && id == vendor && current == connection },
            setOf(vendor),
            registrations,
        )
        val credentials = HostedVendorAuthentication.Credentials(
            vendor.clientId,
            TokenAuthentication.PRIVATE_KEY_JWT,
            "verified",
        )
        verifyScopedRefresh(grants, connection, credentials)
        val original = checkNotNull(grants.issue(vendor, connection))
        assertThat(grants.admit(original.accessToken)?.connectionId).isEqualTo(connection)
        assertThat(grants.admit(original.refreshToken)).isNull()
        assertThat(HostedVendorGrants.allowsTool("propose_payment")).isFalse()
        val concurrent = List(4) {
            async { grants.refresh(original.refreshToken, credentials, HostedOAuthAdmission.RESOURCE, null) }
        }.awaitAll().filterNotNull()
        assertThat(concurrent).hasSize(1)
        assertThat(grants.admit(concurrent.single().accessToken)).isNull()
        assertThat(grants.admit(original.accessToken)).isNull()

        val prePrune = checkNotNull(grants.issue(vendor, connection))
        val afterPrune = checkNotNull(
            grants.refresh(prePrune.refreshToken, credentials, HostedOAuthAdmission.RESOURCE, null),
        )
        pool.preparedQuery(
            "UPDATE mcp_hosted_vendor_tokens SET expires_at = now() WHERE token_digest = $1",
        ).execute(Tuple.of(digest(prePrune.refreshToken))).awaitSuspending()
        store.deleteExpiredBatch()
        assertThat(grants.admit(afterPrune.accessToken)?.connectionId).isEqualTo(connection)
        usable = false
        assertThat(grants.refresh(prePrune.refreshToken, credentials, HostedOAuthAdmission.RESOURCE, null)).isNull()
        usable = true
        assertThat(grants.admit(afterPrune.accessToken)).isNull()

        val next = checkNotNull(grants.issue(vendor, connection))
        usable = false
        assertThat(grants.refresh(next.refreshToken, credentials, HostedOAuthAdmission.RESOURCE, null)).isNull()
        usable = true
        active = false
        assertThat(grants.admit(next.accessToken)).isNull()
        assertThat(grants.refresh(next.refreshToken, credentials, HostedOAuthAdmission.RESOURCE, null)).isNull()
        active = true
        grants.revoke(vendor, connection)
        assertThat(grants.admit(next.accessToken)).isNull()
    }

    private suspend fun verifyProposalRefresh(pool: PgPool) {
        val vendor = Vendor.CHATGPT
        val connection = UUID.randomUUID()
        var proposalApproved = false
        val active = HostedActiveConnection { requester, id -> requester == vendor && id == connection }
        val grants = HostedVendorGrants(
            PgHostedVendorGrants(pool),
            { vendor },
            active,
            active,
            setOf(vendor),
            proposalAuthority = HostedActiveConnection { requester, id ->
                proposalApproved && requester == vendor && id == connection
            },
        )
        val credentials = HostedVendorAuthentication.Credentials(
            vendor.clientId,
            TokenAuthentication.PRIVATE_KEY_JWT,
            "verified",
        )
        val proposal = Scope.BALANCE_AND_PROPOSAL
        val resource = HostedOAuthAdmission.RESOURCE
        val legacy = checkNotNull(grants.issue(vendor, connection))
        assertThat(grants.issue(vendor, connection, vendor.clientId, proposal)).isNull()
        proposalApproved = true
        assertThat(grants.refresh(legacy.refreshToken, credentials, resource, proposal.wire)).isNull()
        val legacyNext = checkNotNull(grants.refresh(legacy.refreshToken, credentials, resource, null))
        assertThat(grants.admit(legacyNext.accessToken)?.scope).isEqualTo(Scope.BALANCE)
        val approved = checkNotNull(grants.issue(vendor, connection, vendor.clientId, proposal))
        val rotated = checkNotNull(grants.refresh(approved.refreshToken, credentials, resource, null))
        assertThat(rotated.scope).isEqualTo(proposal.wire)
        assertThat(grants.admit(rotated.accessToken)?.scope).isEqualTo(proposal)
        proposalApproved = false
        assertThat(grants.refresh(rotated.refreshToken, credentials, resource, null)).isNull()
    }

    private suspend fun verifyAbsoluteConsent(pool: PgPool) {
        val vendor = Vendor.CHATGPT
        val connection = UUID.randomUUID()
        val deadline = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(89, ChronoUnit.DAYS)
        val grants = HostedVendorGrants(
            PgHostedVendorGrants(pool),
            { vendor },
            { grantedVendor, id -> grantedVendor == vendor && id == connection },
            { grantedVendor, id -> grantedVendor == vendor && id == connection },
            setOf(vendor),
        )
        val credentials = HostedVendorAuthentication.Credentials(
            vendor.clientId,
            TokenAuthentication.PRIVATE_KEY_JWT,
            "verified",
        )
        assertThat(
            grants.issue(
                vendor,
                connection,
                vendor.clientId,
                Scope.BALANCE,
                HostedConsentDeadline(Instant.EPOCH, false),
            ),
        ).isNull()
        val tokens =
            checkNotNull(
                grants.issue(
                    vendor,
                    connection,
                    vendor.clientId,
                    Scope.BALANCE,
                    HostedConsentDeadline(deadline, false),
                ),
            )
        assertThat(grants.refresh(tokens.refreshToken, credentials, HostedOAuthAdmission.RESOURCE, null)).isNotNull()
        val row = pool.preparedQuery(
            "SELECT expires_at, consent_expires_at FROM mcp_hosted_vendor_families WHERE connection_id = $1",
        ).execute(Tuple.of(connection)).awaitSuspending().single()
        assertThat(row.getOffsetDateTime("expires_at").toInstant()).isEqualTo(deadline)
        assertThat(row.getOffsetDateTime("consent_expires_at").toInstant()).isEqualTo(deadline)
        verifyIdleLimitedConsent(pool, vendor, deadline)
    }

    private suspend fun verifyIdleLimitedConsent(pool: PgPool, vendor: Vendor, absoluteEnd: Instant) {
        val store = PgHostedVendorGrants(pool)
        for (requestScope in Scope.entries) {
            val identity = PgHostedVendorGrants.Identity(vendor, UUID.randomUUID(), scope = requestScope)
            val access = digest("access-" + identity.connectionId)
            val refresh = digest("refresh-" + identity.connectionId)
            val absolute = HostedConsentDeadline(absoluteEnd, idleLimited = true)
            assertThat(store.create(identity, access, refresh, absolute)).isTrue()
            val thirtyDays = Instant.now().plus(30, ChronoUnit.DAYS)
            val query = pool.preparedQuery(
                "SELECT expires_at, consent_expires_at FROM mcp_hosted_vendor_families WHERE connection_id = $1",
            )
            val params = Tuple.of(identity.connectionId)
            val original = query.execute(params).awaitSuspending().single()
            assertThat(
                original.getOffsetDateTime("expires_at").toInstant(),
            ).isBetween(thirtyDays.minusSeconds(5), thirtyDays)
            val remaining = absoluteEnd.minus(80, ChronoUnit.DAYS)
            pool.preparedQuery(
                """
                UPDATE mcp_hosted_vendor_families SET consent_expires_at = $2,
                    expires_at = statement_timestamp() + interval '1 day' WHERE connection_id = $1
                """.trimIndent(),
            )
                .execute(
                    Tuple.of(identity.connectionId, remaining.atOffset(java.time.ZoneOffset.UTC)),
                ).awaitSuspending()
            val nextRefresh = digest("next" + refresh)
            assertThat(store.rotate(refresh, identity, digest("next" + access), nextRefresh)).isTrue()
            val rotated = query.execute(params).awaitSuspending().single()
            assertThat(rotated.getOffsetDateTime("expires_at").toInstant()).isEqualTo(remaining)
            assertThat(rotated.getOffsetDateTime("consent_expires_at").toInstant()).isEqualTo(remaining)
            pool.preparedQuery(
                "UPDATE mcp_hosted_vendor_families SET expires_at = statement_timestamp() WHERE connection_id = $1",
            )
                .execute(params).awaitSuspending()
            assertThat(store.refreshIdentity(nextRefresh, vendor, vendor.clientId)).isNull()
        }
    }

    private suspend fun verifyScopedRefresh(
        grants: HostedVendorGrants,
        connection: UUID,
        credentials: HostedVendorAuthentication.Credentials,
    ) {
        val scopedCredentials = HostedVendorAuthentication.Credentials(
            SCOPED.clientId,
            TokenAuthentication.PRIVATE_KEY_JWT,
            "verified",
        )
        val scopedGrant = checkNotNull(grants.issue(Vendor.CHATGPT, connection, SCOPED.clientId))
        assertThat(scopedGrant.accessToken).startsWith("obat2_")
        assertThat(grants.refresh(scopedGrant.refreshToken, credentials, HostedOAuthAdmission.RESOURCE, null)).isNull()
        assertThat(grants.refresh(scopedGrant.refreshToken, scopedCredentials, HostedOAuthAdmission.RESOURCE, null))
            .isNotNull()
    }

    private suspend fun verifyApprovedCallback(
        pool: PgPool,
        registration: HostedOAuthAdmission.Registration,
        scope: Scope = Scope.BALANCE,
        consentExpiresAt: Instant? = null,
        signedScope: Scope? = consentExpiresAt?.let { scope },
        independent: Boolean = signedScope != null,
    ) {
        val store = PgHostedOAuthTransactions(pool)
        val protector = LocalAesGcmFieldProtector(mapOf(1 to ByteArray(32) { 9 }), ByteArray(32) { 7 })
        val mapper = ObjectMapper()
        val vendorVerifier = "V".repeat(43)
        val vendor = Vendor.CHATGPT
        val expectedAuthorize = URI.create("https://bank.example/authorize?client_id=bank&request_uri=test")
        val par = mockk<HostedBankParClient>()
        var bankState = ""
        var bankChallenge = ""
        coEvery { par.push(vendor, any(), any(), scope, independent) } answers {
            bankState = secondArg()
            bankChallenge = thirdArg()
            expectedAuthorize
        }
        val requestToStart = authorizationRequest(registration, vendorVerifier, scope)
        val registrations = HostedOAuthAdmission.Registrations(SCOPED)
        val start = HostedOAuthStart(
            store,
            par,
            protector,
            mapper,
            setOf(vendor),
            registrations,
            proposalsEnabled = true,
            independentScopes = if (independent) setOf(scope) else emptySet(),
        )
        val pending = checkNotNull(start.authorize(requestToStart, null))
        val browser = pending.browserBinding
        assertThat(pending.bankAuthorize).isEqualTo(expectedAuthorize)
        assertThat(bankState).hasSize(43).isNotEqualTo(browser)
        assertThat(bankChallenge).hasSize(43).isNotEqualTo(digest(vendorVerifier))

        val connection = UUID.randomUUID()
        val window = signedScope?.let { signedWindow(it, consentExpiresAt) }
        val complete =
            verifiedExchange(store, protector, mapper, registration, scope, connection, bankChallenge, window)
        assertThat(complete.callback(bankState, "D".repeat(43), "approved-bank-code")).isNull()
        val callback = complete.callback(bankState, browser, "approved-bank-code")
        if (independent != (signedScope != null) || (signedScope != null && signedScope != scope)) {
            assertThat(callback).isNull()
            return
        }
        val redirect = checkNotNull(callback)
        assertThat(redirect.query).contains("state=vendor-state")
        assertThat(redirect.toString()).startsWith(registration.callback + "?")
        verifyRedemption(complete, redirect, vendorVerifier, registration)
        assertThat(complete.callback(bankState, browser, "approved-bank-code")).isNull()
    }

    private fun signedWindow(scope: Scope, consentExpiresAt: Instant?): HostedConsentWindow {
        val activated = Instant.now().truncatedTo(ChronoUnit.SECONDS)
        val deadline =
            HostedConsentDeadline(consentExpiresAt ?: activated.plus(90, ChronoUnit.DAYS), idleLimited = true)
        return HostedConsentWindow(scope, activated, deadline)
    }

    private fun verifiedExchange(
        store: PgHostedOAuthTransactions,
        protector: LocalAesGcmFieldProtector,
        mapper: ObjectMapper,
        registration: HostedOAuthAdmission.Registration,
        requestedScope: Scope,
        connection: UUID,
        bankChallenge: String,
        window: HostedConsentWindow?,
    ) = HostedOAuthComplete(
        store,
        { vendor, _, verifier ->
            assertThat(digest(verifier)).isEqualTo(bankChallenge)
            HostedBankCodeExchange.VerifiedConnection(connection, vendor, window)
        },
        { credentials -> Vendor.CHATGPT.takeIf { credentials.proof == "verified-assertion" } },
        { vendor, id, clientId, approved, expiry ->
            assertThat(approved).isEqualTo(requestedScope)
            assertThat(expiry).isEqualTo(window?.deadline)
            HostedVendorTokens("synthetic-opaque-grant", "synthetic-refresh", approved)
                .takeIf { vendor == Vendor.CHATGPT && id == connection && clientId == registration.clientId }
        },
        protector,
        mapper,
        setOf(Vendor.CHATGPT),
        HostedOAuthAdmission.Registrations(SCOPED),
    )

    private fun authorizationRequest(registration: HostedOAuthAdmission.Registration, verifier: String, scope: Scope) =
        AuthorizationRequest(
            registration.clientId,
            registration.callback,
            "code",
            digest(verifier),
            "S256",
            "vendor-state",
            scope.wire,
            HostedOAuthAdmission.RESOURCE,
        )

    private suspend fun verifyRedemption(
        complete: HostedOAuthComplete,
        redirect: URI,
        vendorVerifier: String,
        registration: HostedOAuthAdmission.Registration,
    ) {
        val code = redirect.query.substringAfter("code=").substringBefore("&")
        val credentials = HostedVendorAuthentication.Credentials(
            registration.clientId,
            TokenAuthentication.PRIVATE_KEY_JWT,
            "verified-assertion",
        )
        val request = HostedOAuthComplete.Redemption(
            code,
            vendorVerifier,
            registration.callback,
            HostedOAuthAdmission.RESOURCE,
        )
        val wrongProof = HostedVendorAuthentication.Credentials(
            registration.clientId,
            TokenAuthentication.PRIVATE_KEY_JWT,
            "wrong",
        )
        val other = if (registration.clientId == SCOPED.clientId) Vendor.CHATGPT.clientId else SCOPED.clientId
        val otherRegistration = checkNotNull(HostedOAuthAdmission.Registrations(SCOPED).find(other))
        val otherRequest = HostedOAuthComplete.Redemption(
            code,
            vendorVerifier,
            otherRegistration.callback,
            request.resource,
        )
        val otherClient = HostedVendorAuthentication.Credentials(
            other,
            TokenAuthentication.PRIVATE_KEY_JWT,
            "verified-assertion",
        )
        assertThat(complete.redeem(otherRequest, otherClient)).isNull()
        assertThat(complete.redeem(request, wrongProof)).isNull()
        assertThat(complete.redeem(request, credentials)?.accessToken).isEqualTo("synthetic-opaque-grant")
        assertThat(complete.redeem(request, credentials)).isNull()
    }

    private suspend fun verifyStore(pool: PgPool) = kotlinx.coroutines.coroutineScope {
        val store = PgHostedOAuthTransactions(pool)
        val handle = "A".repeat(43)
        val binding = "B".repeat(43)
        val badBinding = "C".repeat(43)
        val payload = byteArrayOf(1, 2, 3)

        assertThat(store.put(Kind.BANK_CALLBACK, handle, Vendor.CHATGPT, binding, payload)).isTrue()
        assertThat(store.put(Kind.BANK_CALLBACK, handle, Vendor.CLAUDE, binding, payload)).isFalse()
        assertThat(store.consumeBankCallback(handle, badBinding)).isNull()
        assertThat(store.consumeBankCallback(handle, binding)?.sealedPayload).isEqualTo(payload)
        assertThat(store.consumeBankCallback(handle, binding)).isNull()

        assertThat(store.put(Kind.VENDOR_CODE, handle, Vendor.CHATGPT, binding, payload)).isTrue()
        assertThat(store.consumeBankCallback(handle, binding)).isNull()
        assertThat(store.consumeVendorCode(handle, binding, Vendor.CLAUDE)).isNull()
        assertThat(store.consumeVendorCode(handle, badBinding, Vendor.CHATGPT)).isNull()
        val winners = List(8) { async { store.consumeVendorCode(handle, binding, Vendor.CHATGPT) } }.awaitAll()
            .filterNotNull()
        assertThat(winners).hasSize(1)
        assertThat(winners.single().sealedPayload).isEqualTo(payload)

        assertThat(store.put(Kind.VENDOR_CODE, handle, Vendor.CHATGPT, binding, payload)).isTrue()
        pool.query("UPDATE mcp_hosted_oauth_transactions SET expires_at = now()").execute().awaitSuspending()
        assertThat(store.consumeVendorCode(handle, binding, Vendor.CHATGPT)).isNull()
        assertThat(store.deleteExpiredBatch()).isEqualTo(1)
    }
    private companion object {
        val SCOPED = HostedOAuthAdmission.Registration(
            Vendor.CHATGPT,
            "https://chatgpt.com/oauth/fixture/client.json",
            "https://chatgpt.com/connector/oauth/fixture",
        )
    }
}

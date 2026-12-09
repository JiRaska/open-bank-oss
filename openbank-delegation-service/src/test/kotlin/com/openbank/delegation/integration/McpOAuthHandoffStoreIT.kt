// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.integration

import com.openbank.delegation.infrastructure.McpGrantProjectionJob
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.delegation.infrastructure.persistence.repository.McpOAuthHandoffStore
import com.openbank.delegation.it.PostgresTestResource
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.security.McpConnectContext
import com.openbank.libs.security.McpConnectContextV2
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class)
class McpOAuthHandoffStoreIT {
    @Inject
    lateinit var handoffs: McpOAuthHandoffStore

    @Inject
    lateinit var requests: McpConnectRequestStore

    @Inject
    lateinit var pool: Pool

    @Inject
    lateinit var domainMetrics: DomainMetrics

    @Test
    fun `concurrent claims register one visible request and allow same owner retry`(): Unit = onEventLoop {
        val binding = binding()
        val token = reference()
        val parties = listOf(claim(), claim())
        assertThat(handoffs.issue(token, binding)).isTrue()
        assertThat(requests.findForParty(parties.first().partyId, binding.requestRef)).isNull()
        val results = coroutineScope {
            val first = async { handoffs.claimAndRegister(token, parties.first()) }
            val second = async { handoffs.claimAndRegister(token, parties.last()) }
            listOf(first.await(), second.await())
        }
        assertThat(results).containsExactlyInAnyOrder(binding.requestRef, null)
        val owner = parties[results.indexOf(binding.requestRef)]
        val other = parties.first { it != owner }
        assertThat(handoffs.claimAndRegister(token, owner)).isEqualTo(binding.requestRef)
        assertThat(handoffs.claimAndRegister(token, other)).isNull()
        assertThat(requests.findForParty(owner.partyId, binding.requestRef)).isNotNull()
        assertThat(requests.findForParty(other.partyId, binding.requestRef)).isNull()
        assertThat(handoffs.claimedParty(token, binding)).isEqualTo(owner.partyId)
        val changedExpiry = binding.copy(expiresAtEpochSecond = binding.expiresAtEpochSecond + 1)
        assertThat(handoffs.claimedParty(token, changedExpiry)).isNull()
    }

    @Test
    fun `registration conflict rolls back claim`(): Unit = onEventLoop {
        val binding = binding()
        val token = reference()
        val owner = claim()
        val other = claim()
        assertThat(handoffs.issue(token, binding)).isTrue()
        assertThat(requests.register(binding.request(owner.partyId))).isTrue()
        assertThat(handoffs.claimAndRegister(token, other)).isNull()
        assertThat(handoffs.claimedParty(token, binding)).isNull()
        assertThat(handoffs.claimAndRegister(token, owner)).isEqualTo(binding.requestRef)
        assertThat(handoffs.claimedParty(token, binding)).isEqualTo(owner.partyId)
    }

    @Test
    fun `app proves the selected binding before browser polls and SCA stays independent`(): Unit = onEventLoop {
        val binding = binding()
        val token = reference()
        val owner = claim()
        val accountId = UUID.randomUUID()
        val capabilities = setOf("ACCOUNT_READ_BALANCES")
        val base = McpConnectContext(
            binding.clientId,
            "client.test",
            binding.resource,
            "openid",
            binding.requestRef,
            binding.expiresAtEpochSecond,
        )
        val accounts = listOf(McpConnectContextV2.AccountScope(accountId.toString(), capabilities))
        val digest = McpConnectContextV2.of(base, owner.partyId.toString(), null, accounts).payloadSha256()
        assertThat(handoffs.issue(token, binding)).isTrue()
        assertThat(handoffs.claimAndRegister(token, owner)).isEqualTo(binding.requestRef)
        assertThat(handoffs.selectedBinding(binding.requestRef, owner)).isNull()
        assertThat(handoffs.markProven(binding.requestRef, owner, digest)).isFalse()
        val selection = listOf(McpConnectRequestStore.AccountSelection(accountId, capabilities))
        assertThat(requests.select(owner.partyId, binding.requestRef, selection, synthetic = true)).isTrue()
        assertThat(requests.select(owner.partyId, binding.requestRef, selection, synthetic = false)).isTrue()
        val origin = pool.preparedQuery("SELECT synthetic FROM mcp_connect_selected_accounts WHERE request_ref = $1")
            .execute(Tuple.of(binding.requestRef)).awaitSuspending().single().getBoolean("synthetic")
        assertThat(origin).isTrue()
        assertThat(handoffs.selectedBinding(binding.requestRef, owner.copy(keycloakSubject = "other"))).isNull()
        assertThat(handoffs.markProven(binding.requestRef, owner, digest)).isFalse()
        assertThat(handoffs.selectedBinding(binding.requestRef, owner)?.contextSha256).isEqualTo(digest)
        assertThat(handoffs.selectedBinding(binding.requestRef, owner)?.contextSha256).isEqualTo(digest)
        assertThat(handoffs.markProven(binding.requestRef, owner, reference())).isFalse()
        assertThat(handoffs.consume(token, binding)).isNull()
        assertThat(handoffs.markProven(binding.requestRef, owner, digest)).isTrue()
        assertThat(handoffs.claimedParty(token, binding)).isEqualTo(owner.partyId)
        assertThat(handoffs.attestSelectedContext(token, binding, reference())).isFalse()
        assertThat(handoffs.attestSelectedContext(token, binding, digest)).isTrue()
        assertThat(handoffs.consume(token, binding)).isEqualTo(McpOAuthHandoffStore.Receipt(owner, digest))
        assertThat(handoffs.consume(token, binding)).isNull()
        assertThat(requests.findForParty(owner.partyId, binding.requestRef)?.contextSha256).isNull()
    }

    @Test
    fun `expiry cleanup is bounded and keeps replay tombstones and Connect rows`(): Unit = onEventLoop {
        val older = binding()
        val old = binding()
        val recent = binding()
        val active = binding()
        val owner = claim()
        val tokens = List(4) { reference() }
        listOf(older, old, recent, active).forEachIndexed { index, candidate ->
            assertThat(handoffs.issue(tokens[index], candidate)).isTrue()
        }
        assertThat(requests.register(older.request(owner.partyId))).isTrue()
        agePendingHandoff(tokens[0], 30)
        agePendingHandoff(tokens[1], 20)
        agePendingHandoff(tokens[2], 5)

        assertThat(handoffs.purgeExpired(limit = 1)).isEqualTo(1)
        assertThat(handoffs.issue(tokens[0], older)).isTrue()
        assertThat(handoffs.issue(tokens[1], old)).isFalse()
        assertThat(handoffs.purgeExpired(limit = 1)).isEqualTo(1)
        assertThat(handoffs.purgeExpired(limit = 1)).isEqualTo(0)
        assertThat(handoffs.issue(tokens[2], recent)).isFalse()
        assertThat(handoffs.issue(tokens[3], active)).isFalse()
        assertThat(requests.findForParty(owner.partyId, older.requestRef)).isNotNull()
    }

    @Test
    fun `new hosted read activation requires thirty idle days`(): Unit = onEventLoop {
        val party = UUID.randomUUID()
        val request = binding().request(party).copy(
            clientId = "mcp-bank-hosted-chatgpt",
            parJkt = "A".repeat(43),
            scopes = setOf("openid", "mcp:hosted:read:90d"),
        )
        val identity = McpConnectRequestStore.Binding(party, request.clientId, request.parJkt)
        val challenge = McpConnectRequestStore.Challenge(UUID.randomUUID(), reference())
        val stage = McpConnectRequestStore.StageBinding(request.requestRef, identity, challenge, reference())
        val selection =
            listOf(McpConnectRequestStore.AccountSelection(UUID.randomUUID(), setOf("ACCOUNT_READ_BALANCES")))
        assertThat(requests.register(request)).isTrue()
        assertThat(requests.select(party, request.requestRef, selection)).isTrue()
        assertThat(requests.bindChallenge(request.requestRef, identity, challenge)).isTrue()
        assertThat(requests.stage(stage)).isTrue()

        val family = reference()
        val initial = McpConnectRequestStore.HostedRefreshBinding(
            UUID.randomUUID().toString(),
            reference(),
            idleTimeoutSeconds = 2_592_000,
        )
        assertThat(requests.activate(stage, family, initial.copy(idleTimeoutSeconds = null))).isNull()
        assertThat(requests.activate(stage, family, initial.copy(idleTimeoutSeconds = 2_591_999))).isNull()
        val receipt = checkNotNull(requests.activate(stage, family, initial))
        assertThat(receipt.grantLifetime()?.idleTimeoutSeconds).isEqualTo(2_592_000L)
    }

    @Test
    fun `stored pre-V65 hosted read family rotates without idle or proposal escalation`(): Unit = onEventLoop {
        val party = UUID.randomUUID()
        val request = binding().request(party).copy(
            clientId = "mcp-bank-hosted-chatgpt",
            parJkt = "A".repeat(43),
            scopes = setOf("openid", "mcp:hosted:read:90d"),
        )
        val identity = McpConnectRequestStore.Binding(party, request.clientId, request.parJkt)
        val challenge = McpConnectRequestStore.Challenge(UUID.randomUUID(), reference())
        val stage = McpConnectRequestStore.StageBinding(request.requestRef, identity, challenge, reference())
        assertThat(requests.register(request)).isTrue()
        val selection =
            listOf(McpConnectRequestStore.AccountSelection(UUID.randomUUID(), setOf("ACCOUNT_READ_BALANCES")))
        assertThat(requests.select(party, request.requestRef, selection)).isTrue()
        assertThat(requests.bindChallenge(request.requestRef, identity, challenge)).isTrue()
        assertThat(requests.stage(stage)).isTrue()
        val family = reference()
        val initial = McpConnectRequestStore.HostedRefreshBinding(
            UUID.randomUUID().toString(),
            reference(),
            idleTimeoutSeconds = 2_592_000,
        )
        val receipt = checkNotNull(requests.activate(stage, family, initial))
        assertInitialLifetime(receipt)
        // Build the pre-V65 null state only after valid activation: the new activation path must never create it.
        pool.preparedQuery(
            """UPDATE mcp_connect_requests SET hosted_grant_lifecycle = NULL,
               hosted_refresh_last_used_at = NULL WHERE request_ref = $1""",
        ).execute(Tuple.of(request.requestRef)).awaitSuspending()
        assertThat(requests.activeFamily(identity, family)?.grantLifetime()?.idleTimeoutSeconds).isNull()

        val replacements = List(2) { reference() }
        val results = rotateTwice(identity, family, initial, replacements)
        assertThat(results).containsExactlyInAnyOrder(receipt.copy(hasIdleTimeout = false), null)
        val rotated = checkNotNull(results.single { it != null })
        assertThat(rotated.grantLifetime()?.idleTimeoutSeconds).isNull()
        val winningCredential = initial.copy(digest = replacements[results.indexOf(rotated)])
        assertThat(requests.rotateHostedRefresh(identity, family, initial, reference())).isNull()
        assertThat(
            requests.rotateHostedRefresh(
                identity,
                family,
                winningCredential.copy(lifecycle = "hosted_read_propose_90d"),
                reference(),
            ),
        ).isNull()
        val persisted = pool.preparedQuery(
            """SELECT g.resource_id, c.capability FROM delegation_grants g
               JOIN delegation_capabilities c ON c.grant_id = g.id
               WHERE g.mcp_connection_id = $1""",
        ).execute(Tuple.of(receipt.connectionId)).awaitSuspending()
            .map { it.getUUID("resource_id") to it.getString("capability") }
        assertThat(persisted).containsExactly(selection.single().accountId to "ACCOUNT_READ_BALANCES")
        ageHostedFamily(request.requestRef)
        val legacy = checkNotNull(requests.activeFamily(identity, family)).grantLifetime()
        assertThat(legacy?.lifecycle).isEqualTo("hosted_read_90d")
        assertThat(legacy?.idleTimeoutSeconds).isNull()
        assertThat(requests.revoke(party, receipt.connectionId)).isTrue()
        assertThat(requests.rotateHostedRefresh(identity, family, winningCredential, reference())).isNull()
        assertThat(requests.activeFamily(identity, family)).isNull()
    }

    @Test
    fun `hosted proposal consent keeps per-account selection and stops after thirty idle days`(): Unit = onEventLoop {
        val party = UUID.randomUUID()
        val request = binding().request(party).copy(
            clientId = "mcp-bank-hosted-chatgpt",
            parJkt = "A".repeat(43),
            scopes = setOf("openid", "mcp:payment:propose", "mcp:hosted:read-propose:90d"),
        )
        val identity = McpConnectRequestStore.Binding(party, request.clientId, request.parJkt)
        val challenge = McpConnectRequestStore.Challenge(UUID.randomUUID(), reference())
        val stage = McpConnectRequestStore.StageBinding(request.requestRef, identity, challenge, reference())
        val selection = listOf(
            McpConnectRequestStore.AccountSelection(
                UUID.randomUUID(),
                setOf("ACCOUNT_READ_BALANCES", "ACCOUNT_VIEW_DETAILS", "ACCOUNT_PROPOSE_PAYMENT"),
            ),
            McpConnectRequestStore.AccountSelection(UUID.randomUUID(), setOf("ACCOUNT_READ_BALANCES")),
        )
        assertThat(requests.register(request)).isTrue()
        assertThat(requests.select(party, request.requestRef, selection)).isTrue()
        assertThat(requests.bindChallenge(request.requestRef, identity, challenge)).isTrue()
        assertThat(requests.stage(stage)).isTrue()
        val family = reference()
        val initial = McpConnectRequestStore.HostedRefreshBinding(
            UUID.randomUUID().toString(),
            reference(),
            "hosted_read_propose_90d",
            2_592_000,
        )
        assertThat(requests.activate(stage, family, initial.copy(lifecycle = "hosted_read_90d"))).isNull()
        val receipt = checkNotNull(requests.activate(stage, family, initial))
        assertThat(requests.activate(stage, family, initial)).isEqualTo(receipt)
        val lifetime = checkNotNull(receipt.grantLifetime())
        assertThat(lifetime.lifecycle).isEqualTo("hosted_read_90d")
        assertThat(lifetime.consentProfile).isEqualTo("hosted_read_propose_90d")
        assertThat(lifetime.idleTimeoutSeconds).isEqualTo(2_592_000L)
        assertThat(lifetime.expiresAtEpochSecond - lifetime.activatedAtEpochSecond).isEqualTo(7_776_000L)
        val persisted = pool.preparedQuery(
            """SELECT g.resource_id, c.capability FROM delegation_grants g
               JOIN delegation_capabilities c ON c.grant_id = g.id
               WHERE g.mcp_connection_id = $1""",
        ).execute(Tuple.of(receipt.connectionId)).awaitSuspending()
            .groupBy({ it.getUUID("resource_id") }, { it.getString("capability") })
        assertThat(persisted.mapValues { it.value.toSet() }).isEqualTo(
            selection.associate {
                it.accountId to
                    it.capabilities
            },
        )
        val next = reference()
        assertThat(requests.rotateHostedRefresh(identity, family, initial, next)).isEqualTo(receipt)
        ageHostedFamily(request.requestRef)
        assertThat(requests.activeFamily(identity, family)).isNull()
        assertThat(requests.listConnections(party).single().status)
            .isEqualTo(McpConnectRequestStore.McpConnectionStatus.EXPIRED)
        assertThat(requests.rotateHostedRefresh(identity, family, initial.copy(digest = next), reference())).isNull()
    }

    private suspend fun ageHostedFamily(requestRef: String) {
        pool.preparedQuery(
            """UPDATE mcp_connect_requests SET staged_at = staged_at - interval '31 days',
               activated_at = activated_at - interval '31 days',
               grant_valid_until = grant_valid_until - interval '31 days',
               hosted_refresh_last_used_at = hosted_refresh_last_used_at - interval '31 days' WHERE request_ref = $1""",
        ).execute(Tuple.of(requestRef)).awaitSuspending()
    }

    @Test
    fun `projection counts live grants across hosted and local clients without identifying customers`(): Unit =
        onEventLoop {
            val party = UUID.randomUUID()
            val named = "client-" + reference().take(12)
            val registry = SimpleMeterRegistry()
            val job = McpGrantProjectionJob(pool, registry, domainMetrics, Optional.of(listOf(named)))
            fun grants(client: String) = registry.get("openbank.delegation.mcp.active.grants")
                .tag("client", client).gauge().value()
            fun clients() = registry.get("openbank.delegation.mcp.connected.clients").gauge().value()

            assertThat(clients()).isNaN()
            assertThat(grants(named)).isNaN()
            job.refresh()
            val previousClients = clients()
            val previousUnlisted = grants("unlisted")
            assertThat(grants(named)).isZero()

            val hosted = activateForProjection(party, named, null, accountCount = 2)
            val local = activateForProjection(party, "urn:test:" + reference(), "A".repeat(43), accountCount = 1)
            val legacy = activateForProjection(party, "urn:test:" + reference(), "B".repeat(43), accountCount = 1)
            pool.preparedQuery("UPDATE delegation_grants SET mcp_connection_id = NULL WHERE mcp_connection_id = $1")
                .execute(Tuple.of(legacy)).awaitSuspending()

            job.refresh()
            assertThat(grants(named)).isEqualTo(2.0)
            assertThat(grants("unlisted")).isEqualTo(previousUnlisted + 2.0)
            assertThat(clients()).isEqualTo(previousClients + 3.0)
            val labels = registry.find("openbank.delegation.mcp.active.grants").gauges()
                .flatMap { it.id.tags }.map { it.value }
            assertThat(labels).containsExactlyInAnyOrder(named, "unlisted")

            assertThat(requests.revoke(party, hosted)).isTrue()
            pool.preparedQuery(
                """UPDATE delegation_grants SET valid_from = now() - interval '2 days',
                   valid_to = now() - interval '1 day' WHERE mcp_connection_id = $1""",
            ).execute(Tuple.of(local)).awaitSuspending()
            pool.preparedQuery(
                """UPDATE delegation_grants SET valid_from = now() + interval '1 hour'
                   WHERE grantor_party_id = $1 AND mcp_connection_id IS NULL""",
            ).execute(Tuple.of(party)).awaitSuspending()
            job.refresh()
            assertThat(grants(named)).isZero()
            assertThat(grants("unlisted")).isEqualTo(previousUnlisted)
            assertThat(clients()).isEqualTo(previousClients)
        }

    private suspend fun activateForProjection(party: UUID, client: String, key: String?, accountCount: Int): UUID {
        val request = binding().request(party).copy(clientId = client, parJkt = key)
        val owner = McpConnectRequestStore.Binding(party, client, key)
        val challenge = McpConnectRequestStore.Challenge(UUID.randomUUID(), reference())
        val stage = McpConnectRequestStore.StageBinding(request.requestRef, owner, challenge, reference())
        val selection = List(accountCount) {
            McpConnectRequestStore.AccountSelection(UUID.randomUUID(), setOf("ACCOUNT_READ_BALANCES"))
        }
        check(requests.register(request))
        check(requests.select(party, request.requestRef, selection))
        check(requests.bindChallenge(request.requestRef, owner, challenge))
        check(requests.stage(stage))
        return checkNotNull(requests.activate(stage, reference(), null)).connectionId
    }

    private fun assertInitialLifetime(receipt: McpConnectRequestStore.ActivationReceipt) {
        val lifetime = checkNotNull(receipt.grantLifetime())
        assertThat(lifetime.expiresAtEpochSecond - lifetime.activatedAtEpochSecond).isEqualTo(7_776_000L)
        assertThat(lifetime.idleTimeoutSeconds).isEqualTo(2_592_000L)
    }

    private suspend fun rotateTwice(
        identity: McpConnectRequestStore.Binding,
        family: String,
        initial: McpConnectRequestStore.HostedRefreshBinding,
        replacements: List<String>,
    ) = coroutineScope {
        replacements.map { nonce ->
            async { requests.rotateHostedRefresh(identity, family, initial, nonce) }
        }.map { it.await() }
    }

    private suspend fun agePendingHandoff(token: String, minutes: Int) {
        pool.preparedQuery(
            """
            UPDATE mcp_oauth_handoffs
            SET created_at = statement_timestamp() - (($2::int + 1) * INTERVAL '1 minute'),
                expires_at = statement_timestamp() - ($2::int * INTERVAL '1 minute')
            WHERE token_sha256 = $1 AND claimed_at IS NULL
            """.trimIndent(),
        ).execute(Tuple.of(token, minutes)).awaitSuspending()
    }

    private fun reference() = UUID.randomUUID().toString().replace("-", "").repeat(2)

    private fun claim() = McpOAuthHandoffStore.Claim(UUID.randomUUID(), UUID.randomUUID().toString())

    private fun binding() = McpOAuthHandoffStore.Binding(
        requestRef = reference(),
        issuer = "https://issuer.test/realms/customers",
        clientId = "synthetic-hosted-client",
        resource = "https://mcp.test/customer/mcp",
        redirectUri = "https://client.test/callback",
        sessionRef = reference(),
        kind = McpOAuthHandoffStore.BindingKind.HOSTED,
        parJkt = null,
        scopes = setOf("openid"),
        expiresAtEpochSecond = Instant.now().plusSeconds(120).epochSecond,
    )

    private fun McpOAuthHandoffStore.Binding.request(party: UUID) = McpConnectRequestStore.Request(
        requestRef = requestRef,
        partyId = party,
        clientId = clientId,
        parJkt = parJkt,
        redirectHost = "client.test",
        resource = resource,
        scopes = scopes,
        expiresAt = OffsetDateTime.ofInstant(Instant.ofEpochSecond(expiresAtEpochSecond), ZoneOffset.UTC),
    )

    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        uni(CoroutineScope(Dispatchers.Unconfined)) { block() }
    }
}

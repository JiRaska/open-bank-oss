// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.integration

import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.infrastructure.messaging.PartyErasureConsumer
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectRequestStore
import com.openbank.delegation.infrastructure.persistence.repository.McpConnectionActivityStore
import com.openbank.delegation.it.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.hamcrest.Matchers.equalTo
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * #16650 over real HTTP + PostgreSQL: mcp-service records, the edge reads — each only as itself,
 * each only for the party that owns the connection — plus the coalesced last-use stamp, the
 * display name captured at activation, and erasure.
 */
@QuarkusTest
// Same profile and resources as PaymentProposalApiIT: one Quarkus boot shared by both (#16650).
@TestProfile(PaymentProposalApiIT.ConnectProfile::class)
@QuarkusTestResource(PaymentProposalApiIT.InMemoryKafka::class)
@QuarkusTestResource(PostgresTestResource::class)
class McpConnectionActivityIT {

    @Inject
    lateinit var store: McpConnectRequestStore

    @Inject
    lateinit var erasure: PartyErasureConsumer

    @Inject
    lateinit var activityStore: McpConnectionActivityStore

    private val party = UUID.randomUUID()

    // ---- ingest: mcp-service only ----

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `mcp-service records only onto a connection of the named party and client`() {
        val connection = seedConnection(party)
        val grant = seedGrant(party, connection)
        val stranger = UUID.randomUUID()
        ingest(
            record(party, connection = connection, tool = "get_balance"),
            record(party, connection = null, grant = grant, tool = "list_transactions", outcome = "DENIED"),
            // another party naming this connection, and this party naming another client: both dropped
            record(stranger, connection = connection),
            record(party, connection = connection, client = "mcp-other-client"),
            // stale telemetry is dropped rather than back-dated
            record(party, connection = connection, at = Instant.now().minus(2, ChronoUnit.HOURS)),
        ).statusCode(200).body("received", equalTo(5)).body("stored", equalTo(2))
        assertThat(activityRows(connection)).isEqualTo(2)
        assertThat(grantIds(connection)).containsExactlyInAnyOrder(grant, null)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `ingest refuses the customer-party header and malformed records`() {
        val connection = seedConnection(party)
        given().contentType(ContentType.JSON).header(HDR, party.toString())
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .body(batch(record(party, connection = connection)))
            .post(INGEST).then().statusCode(403)
        // A malformed RECORD is dropped and counted; its valid neighbours are still stored.
        ingest(
            record(party, connection = connection, tool = "Get Balance; drop"),
            record(party, connection = connection, outcome = "MAYBE"),
            record(party, connection = connection),
        ).statusCode(200).body("stored", equalTo(1)).body("rejected", equalTo(2))
        assertThat(activityRows(connection)).isEqualTo(1)
        clearActivity(connection)
        given().contentType(ContentType.JSON).header("Idempotency-Key", UUID.randomUUID().toString())
            .body("""{"entries":[]}""").post(INGEST).then().statusCode(400)
        ingest(record(party, connection = connection), key = null).statusCode(400)
        ingest(record(party, connection = connection), key = "not-a-uuid").statusCode(400)
        assertThat(activityRows(connection)).isZero()
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `a replayed batch key stores nothing`() {
        val connection = seedConnection(party)
        val key = UUID.randomUUID().toString()
        ingest(record(party, connection = connection), key = key).statusCode(200).body("stored", equalTo(1))
        ingest(record(party, connection = connection), key = key).statusCode(200).body("stored", equalTo(0))
        assertThat(activityRows(connection)).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `the edge cannot record activity`() {
        val connection = seedConnection(party)
        ingest(record(party, connection = connection)).statusCode(403)
        assertThat(activityRows(connection)).isZero()
    }

    // ---- read: the edge, for the owning party only ----

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `activity is newest first, keyset paged, and minimal`() {
        val connection = seedConnection(party)
        val base = Instant.now().minus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS)
        listOf("list_accounts", "get_balance", "list_transactions").forEachIndexed { i, tool ->
            insertActivity(connection, tool, base.plusSeconds(i.toLong()))
        }
        val first = read(party, connection, limit = 2).statusCode(200)
            .body("entries", hasSize<Any>(2))
            .body("entries[0].tool", equalTo("list_transactions"))
            .body("entries[0].occurredAt", equalTo(base.plusSeconds(2).toString()))
            .body("entries[1].tool", equalTo("get_balance"))
            .body("entries[0].keySet().size()", equalTo(4))
            .extract().path<String>("nextCursor")
        read(party, connection, limit = 2, cursor = first).statusCode(200)
            .body("entries", hasSize<Any>(1))
            .body("entries[0].tool", equalTo("list_accounts"))
            .body("entries[0].outcome", equalTo("ALLOWED"))
            .body("nextCursor", nullValue())
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `another party's connection and an unknown one are the same 404, bad paging is 400`() {
        val connection = seedConnection(party)
        insertActivity(connection, "get_balance", Instant.now())
        read(UUID.randomUUID(), connection).statusCode(404)
        read(party, UUID.randomUUID()).statusCode(404)
        read(party, connection, limit = 0).statusCode(400)
        read(party, connection, limit = 101).statusCode(400)
        read(party, connection, cursor = "not-a-cursor").statusCode(400)
        read(party, connection, rawLimit = "abc").statusCode(400)
        // In-format but out of Postgres' timestamptz range: must be a 400, never a 22008 -> 500.
        val hostile = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("v1:-9223372036854775808:1".toByteArray())
        read(party, connection, cursor = hostile).statusCode(400)
        read(party, connection).statusCode(200).body("entries", hasSize<Any>(1))
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `mcp-service cannot read a customer's activity`() {
        val connection = seedConnection(party)
        read(party, connection).statusCode(403)
    }

    // ---- last use, display name, erasure ----

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-mcp"), Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `last use is coalesced to one write per five minutes`() {
        val connection = seedConnection(party)
        assertThat(lastUsed(connection)).isNull()
        ingest(record(party, connection = connection)).statusCode(200)
        assertThat(lastUsed(connection)).isNotNull()
        val recent = Instant.now().minus(1, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.MICROS)
        setLastUsed(connection, recent)
        ingest(record(party, connection = connection)).statusCode(200)
        assertThat(lastUsed(connection)).isEqualTo(recent)
        val stale = Instant.now().minus(10, ChronoUnit.MINUTES)
        setLastUsed(connection, stale)
        ingest(record(party, connection = connection)).statusCode(200)
        assertThat(lastUsed(connection)).isAfter(Instant.now().minus(1, ChronoUnit.MINUTES))
    }

    @Test
    @TestSecurity(user = EDGE, roles = ["ROLE_OPERATOR"])
    @OidcSecurity(
        claims = [
            Claim(
                key = "sub",
                value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90",
            ), Claim(key = "azp", value = "openbank-edge"), Claim(key = "preferred_username", value = EDGE),
        ],
    )
    fun `the connection list carries the captured name and the last use`() {
        val ref = seedStaged(party)
        val receipt = runBlocking { store.activate(stage(ref, party), hex('e'), null) }
        assertThat(receipt).isNotNull
        val connection = receipt!!.connectionId
        setLastUsed(connection, Instant.ofEpochSecond(1_800_000_000))
        given().header(HDR, party.toString()).get(LIST).then().statusCode(200)
            .body("connections[0].connectionId", equalTo(connection.toString()))
            .body("connections[0].clientName", equalTo("Reference Assistant"))
            .body("connections[0].lastUsedAtEpochSecond", equalTo(1_800_000_000))
    }

    @Test
    fun `PARTY_ERASED deletes the party's activity and last use, and only theirs`() {
        val mine = seedConnection(party)
        val other = UUID.randomUUID()
        val theirs = seedConnection(other)
        insertActivity(mine, "get_balance", Instant.now())
        insertActivity(theirs, "get_balance", Instant.now())
        setLastUsed(mine, Instant.now())
        runBlocking {
            erasure.consume("""{"eventType":"PARTY_UPDATED","partyId":"$party"}""")
        }
        assertThat(activityRows(mine)).isEqualTo(1)
        runBlocking {
            erasure.consume("""{"eventType":"PARTY_ERASED","partyId":"$party","erasedAt":"2026-12-02T00:00:00Z"}""")
            erasure.consume("not json")
        }
        assertThat(activityRows(mine)).isZero()
        assertThat(lastUsed(mine)).isNull()
        assertThat(activityRows(theirs)).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = MCP, roles = ["ROLE_API"])
    @OidcSecurity(
        claims = [
            Claim(key = "sub", value = "5f0c2a8e-7d1b-4c3e-9a6f-2b8d4e1c7a90"),
            Claim(key = "azp", value = "openbank-mcp"),
            Claim(key = "preferred_username", value = MCP),
        ],
    )
    fun `an erased party's still-active connection records nothing afterwards`() {
        val connection = seedConnection(party)
        ingest(record(party, connection = connection)).statusCode(200).body("stored", equalTo(1))
        runBlocking {
            erasure.consume("""{"eventType":"PARTY_ERASED","partyId":"$party","erasedAt":"2026-12-02T00:00:00Z"}""")
        }
        assertThat(activityRows(connection)).isZero()
        ingest(record(party, connection = connection)).statusCode(200).body("stored", equalTo(0))
        assertThat(activityRows(connection)).isZero()
        assertThat(lastUsed(connection)).isNull()
    }

    /**
     * The erasure race (#16650 review). PRODUCTION [McpConnectionActivityStore.record] runs and is
     * parked by its test seam after inserting, before committing. The party advisory lock must
     * then be visible in `pg_locks`, the erasure must WAIT for it, and after both finish nothing
     * may remain. Without the record-side lock the lock never appears and the erasure finishes
     * first, so its DELETE misses the uncommitted row and the commit resurrects it.
     *
     * Every wait is on an OBSERVABLE barrier, never a fixed sleep: the erasure is proven to be
     * blocked by asking Postgres for a backend waiting on THIS party's production advisory key
     * whose blocker holds it (`pg_blocking_pids`), scoped to the current database. A background
     * failure is rethrown as the cause instead of surfacing as a timeout or an "is not done"
     * mismatch.
     */
    @Test
    fun `an erasure racing an in-flight ingest leaves nothing behind`() {
        val connection = seedConnection(party)
        val gate = java.util.concurrent.CompletableFuture<Void>()
        activityStore.commitGate = gate
        try {
            val ingest = java.util.concurrent.CompletableFuture.supplyAsync {
                runBlocking { activityStore.record(UUID.randomUUID(), listOf(storeRecord(connection))) }
            }
            awaitBarrier("record() holds the party lock mid-transaction", ingest) { advisoryLocksHeld() > 0 }
            // The gate stays set: record() reads it lazily at beforeCommit(), so clearing it here let
            // the ingest commit unparked whenever the lock was observed before the insert finished
            // (the #18040 flake). eraseParty() never consults the seam, so it cannot park on it.
            val erased = java.util.concurrent.CompletableFuture.runAsync {
                runBlocking {
                    erasure.consume(
                        """{"eventType":"PARTY_ERASED","partyId":"$party","erasedAt":"2026-12-02T00:00:00Z"}""",
                    )
                }
            }
            awaitBarrier("erasure must wait for the in-flight ingest's party lock", erased) {
                advisoryLockWaiters() > 0
            }
            assertThat(erased).describedAs("erasure must still be parked behind the ingest").isNotDone
            gate.complete(null)
            assertThat(ingest.get(30, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(1)
            erased.get(30, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            activityStore.commitGate = null
            gate.complete(null)
        }
        assertThat(activityRows(connection)).isZero()
    }

    private fun storeRecord(connection: UUID) = McpConnectionActivityStore.Record(
        party,
        CLIENT,
        connection,
        null,
        "get_balance",
        "ACCOUNT_READ_BALANCES",
        McpConnectionActivityStore.Outcome.ALLOWED,
        Instant.now(),
    )

    /**
     * Polls [observed] until it holds. Fails at once, with the background exception as the
     * cause, if [background] completes first: exceptionally (the real error, not a timeout), or
     * normally (it never waited, so the barrier can no longer be reached).
     */
    private fun awaitBarrier(
        what: String,
        background: java.util.concurrent.CompletableFuture<*>,
        observed: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(LOCK_WAIT_MS)
        while (!observed()) {
            if (background.isDone) {
                runCatching { background.join() }.exceptionOrNull()?.let {
                    throw AssertionError("$what: background call failed", it.cause ?: it)
                }
                throw AssertionError("$what: background call finished before the barrier was observed")
            }
            check(System.nanoTime() < deadline) { "$what: barrier not observed within ${LOCK_WAIT_MS}ms" }
            Thread.sleep(POLL_MS)
        }
    }

    /** Erasure backends WAITING on this party's production lock, blocked by a backend that holds it. */
    private fun advisoryLockWaiters(): Int = partyLockCount(
        "and not w.granted and exists (select 1 from pg_locks h, k where h.locktype = 'advisory' and h.granted " +
            "and h.database = w.database and h.classid::bigint = k.hi and h.objid::bigint = k.lo " +
            "and h.objsubid = 1 and h.pid = any(pg_blocking_pids(w.pid)))",
    )

    /** Backends HOLDING this party's production lock (`McpConnectionActivityStore.LOCK_PARTIES`). */
    private fun advisoryLocksHeld(): Int = partyLockCount("and w.granted")

    /**
     * Counts `pg_locks` rows for exactly the key `record()`/`eraseParty()` take for [party], in this
     * database only: other advisory users (payment proposals) share the cluster and must not satisfy
     * a barrier. The key is computed in SQL from the production expression so it cannot drift; a
     * single-bigint advisory lock is stored as classid = high 32 bits, objid = low 32, objsubid = 1.
     */
    private fun partyLockCount(predicate: String): Int = jdbc().use { c ->
        c.prepareStatement(
            "with k as (select (key >> 32) & 4294967295 as hi, key & 4294967295 as lo " +
                "from (select hashtext('mcp-activity:' || ?::uuid::text)::bigint as key) s) " +
                "select count(*) from pg_locks w, k where w.locktype = 'advisory' " +
                "and w.database = (select oid from pg_database where datname = current_database()) " +
                "and w.classid::bigint = k.hi and w.objid::bigint = k.lo and w.objsubid = 1 " + predicate,
        ).use { st ->
            st.setObject(1, party)
            st.executeQuery().use { r ->
                r.next()
                r.getInt(1)
            }
        }
    }

    // ---- helpers ----

    private fun clearActivity(connection: UUID) = jdbc().use { c ->
        c.prepareStatement("delete from mcp_connection_activity where connection_id = ?").use { st ->
            st.setObject(1, connection)
            st.executeUpdate()
        }
    }

    private fun ingest(vararg records: String, key: String? = UUID.randomUUID().toString()) =
        given().contentType(ContentType.JSON)
            .apply { key?.let { header("Idempotency-Key", it) } }
            .body(batch(*records)).post(INGEST).then()

    private fun read(
        owner: UUID,
        connection: UUID,
        limit: Int? = null,
        cursor: String? = null,
        rawLimit: String? = null,
    ) = given().header(HDR, owner.toString())
        .apply { (rawLimit ?: limit?.toString())?.let { queryParam("limit", it) } }
        .apply { cursor?.let { queryParam("cursor", it) } }
        .get("$LIST/$connection/activity").then()

    private fun batch(vararg records: String) = """{"entries":[${records.joinToString(",")}]}"""

    @Suppress("LongParameterList")
    private fun record(
        owner: UUID,
        connection: UUID?,
        grant: UUID? = null,
        client: String = CLIENT,
        tool: String = "get_balance",
        outcome: String = "ALLOWED",
        at: Instant = Instant.now(),
    ): String = buildString {
        append("""{"partyId":"$owner","clientId":"$client",""")
        connection?.let { append(""""connectionId":"$it",""") }
        grant?.let { append(""""grantId":"$it",""") }
        append(""""tool":"$tool","capability":"ACCOUNT_READ_BALANCES","outcome":"$outcome","occurredAt":"$at"}""")
    }

    private fun jdbc(): Connection = DriverManager.getConnection(
        ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String::class.java),
        "openbank",
        "openbank_secret",
    )

    private fun hex(c: Char) = c.toString().repeat(64)

    private fun ref() = UUID.randomUUID().toString().replace("-", "").repeat(2)

    private fun seedConnection(owner: UUID): UUID {
        val connection = UUID.randomUUID()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into mcp_connect_requests
                    (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at,
                     challenge_id, context_sha256, code_binding_ref, staged_at, refresh_family_ref,
                     connection_id, activated_at, grant_valid_until)
                values (?, ?, ?, ?, '127.0.0.1', 'https://mcp.test/customer/mcp', array['openid'],
                        now() + interval '1 minute', gen_random_uuid(), ?, ?, now() - interval '1 minute', ?, ?,
                        now() - interval '30 seconds', now() + interval '1 day')
                """.trimIndent(),
            ).use { s ->
                s.setString(1, ref())
                s.setObject(2, owner)
                s.setString(3, CLIENT)
                s.setString(4, JKT)
                s.setString(5, ref())
                s.setString(6, ref())
                s.setString(7, ref())
                s.setObject(8, connection)
                s.executeUpdate()
            }
        }
        return connection
    }

    private fun seedGrant(owner: UUID, connection: UUID): UUID {
        val id = UUID.randomUUID()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into delegation_grants
                    (id, grantor_party_id, grantee_party_id, resource_type, resource_id, valid_from, status,
                     grantee_type, grantee_client_id, grantee_key_thumbprint, mcp_connection_id)
                values (?, ?, ?, 'ACCOUNT', ?, now() - interval '1 day', 'ACTIVE', 'MCP_CLIENT', ?, ?, ?)
                """.trimIndent(),
            ).use { s ->
                s.setObject(1, id)
                s.setObject(2, owner)
                s.setObject(3, DelegationGrant.mcpClientGranteeId(CLIENT))
                s.setObject(4, UUID.randomUUID())
                s.setString(5, CLIENT)
                s.setString(6, JKT)
                s.setObject(7, connection)
                s.executeUpdate()
            }
        }
        return id
    }

    private val challenge = UUID.randomUUID()

    private fun seedStaged(owner: UUID): String {
        val ref = ref()
        jdbc().use { c ->
            c.prepareStatement(
                """
                insert into mcp_connect_requests
                    (request_ref, party_id, client_id, par_jkt, redirect_host, resource, scopes, expires_at,
                     challenge_id, context_sha256, code_binding_ref, staged_at)
                values (?, ?, ?, ?, '127.0.0.1', 'https://mcp.test/customer/mcp', array['openid'],
                        now() + interval '5 minutes', ?, ?, ?, now() - interval '1 second')
                """.trimIndent(),
            ).use { s ->
                s.setString(1, ref)
                s.setObject(2, owner)
                s.setString(3, CLIENT)
                s.setString(4, JKT)
                s.setObject(5, challenge)
                s.setString(6, hex('c'))
                s.setString(7, hex('d'))
                s.executeUpdate()
            }
            c.prepareStatement(
                """
                insert into mcp_connect_selected_accounts (request_ref, account_id, capabilities, synthetic)
                values (?, ?, array['ACCOUNT_READ_BALANCES'], false)
                """.trimIndent(),
            ).use { s ->
                s.setString(1, ref)
                s.setObject(2, UUID.randomUUID())
                s.executeUpdate()
            }
        }
        return ref
    }

    private fun stage(ref: String, owner: UUID) = McpConnectRequestStore.StageBinding(
        ref,
        McpConnectRequestStore.Binding(owner, CLIENT, JKT),
        McpConnectRequestStore.Challenge(challenge, hex('c')),
        hex('d'),
    )

    private fun insertActivity(connection: UUID, tool: String, at: Instant) = jdbc().use { c ->
        c.prepareStatement(
            """
            insert into mcp_connection_activity (connection_id, tool, capability, outcome, occurred_at)
            values (?, ?, 'ACCOUNT_READ_BALANCES', 'ALLOWED', ?)
            """.trimIndent(),
        ).use { s ->
            s.setObject(1, connection)
            s.setString(2, tool)
            s.setObject(3, java.time.OffsetDateTime.ofInstant(at, java.time.ZoneOffset.UTC))
            s.executeUpdate()
        }
    }

    private fun activityRows(connection: UUID): Int = jdbc().use { c ->
        c.prepareStatement("select count(*) from mcp_connection_activity where connection_id = ?").use { s ->
            s.setObject(1, connection)
            s.executeQuery().use { r ->
                r.next()
                r.getInt(1)
            }
        }
    }

    private fun grantIds(connection: UUID): List<UUID?> = jdbc().use { c ->
        c.prepareStatement("select grant_id from mcp_connection_activity where connection_id = ?").use { s ->
            s.setObject(1, connection)
            s.executeQuery().use(::readIds)
        }
    }

    private fun readIds(r: java.sql.ResultSet): List<UUID?> {
        val ids = mutableListOf<UUID?>()
        while (r.next()) ids += r.getObject(1) as? UUID
        return ids
    }

    private fun lastUsed(connection: UUID): Instant? = jdbc().use { c ->
        c.prepareStatement("select last_used_at from mcp_connect_requests where connection_id = ?").use { s ->
            s.setObject(1, connection)
            s.executeQuery().use { r ->
                r.next()
                r.getObject(1, java.time.OffsetDateTime::class.java)?.toInstant()
            }
        }
    }

    private fun setLastUsed(connection: UUID, at: Instant) = jdbc().use { c ->
        c.prepareStatement("update mcp_connect_requests set last_used_at = ? where connection_id = ?").use { s ->
            s.setObject(1, java.time.OffsetDateTime.ofInstant(at, java.time.ZoneOffset.UTC))
            s.setObject(2, connection)
            s.executeUpdate()
        }
    }

    private companion object {
        const val MCP = "service-account-openbank-mcp"
        const val EDGE = "service-account-openbank-edge"
        const val HDR = "X-Customer-Party-Id"
        const val CLIENT = "mcp-hosted-reference"
        const val JKT = "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs"
        const val LOCK_WAIT_MS = 15_000L
        const val POLL_MS = 50L
        const val INGEST = "/api/v1/delegations/mcp-client/activity"
        const val LIST = "/api/v1/delegations/mcp-connect/customer/connections"
    }
}

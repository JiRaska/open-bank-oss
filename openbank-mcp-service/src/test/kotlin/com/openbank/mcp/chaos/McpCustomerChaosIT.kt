// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.chaos

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.libs.testing.mtls.ProductionListenerKeys
import com.openbank.mcp.GatewayTls
import com.openbank.mcp.OidcItKeys
import com.openbank.mcp.infrastructure.customer.CustomerChannel
import com.openbank.mcp.infrastructure.customer.CustomerDownstream
import com.openbank.mcp.infrastructure.customer.DownstreamRefused
import com.openbank.mcp.infrastructure.customer.DpopTestProofs
import com.openbank.mcp.infrastructure.customer.ValkeyDpopReplayStore
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.TokenAuthentication
import com.openbank.mcp.infrastructure.oauth.HostedOAuthAdmission.Vendor
import com.openbank.mcp.infrastructure.oauth.HostedOAuthComplete
import com.openbank.mcp.infrastructure.oauth.HostedVendorAuthentication
import com.openbank.mcp.infrastructure.oauth.PinnedHostedVendorAuthentication
import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import eu.rekawek.toxiproxy.model.ToxicDirection
import io.quarkus.redis.datasource.ReactiveRedisDataSource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.response.ExtractableResponse
import io.restassured.response.Response
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.inject.Inject
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jose4j.jwk.JsonWebKey
import org.jose4j.jwk.JsonWebKeySet
import org.jose4j.jwk.RsaJwkGenerator
import org.jose4j.jws.AlgorithmIdentifiers
import org.jose4j.jws.JsonWebSignature
import org.jose4j.jwt.JwtClaims
import org.jose4j.jwt.NumericDate
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Chaos layer of the customer MCP channel (#16617 layer 7, ADR-0383 P4/D4/D5): each dependency the
 * channel consults is cut or slowed through Toxiproxy while the request goes through the REAL stack —
 * TLS listener, real customers-realm OIDC tenant fetching its JWKS over the network, real Valkey —
 * and the answer is asserted exactly.
 *
 * Valkey consumers enumerated from `src/main` (every `ValkeyCommands` caller):
 * 1. the DPoP replay peek and claim (`ValkeyDpopReplayStore`) on `/customer/mcp`;
 * 2. the D5.3 budgets (`ValkeyCustomerThrottles`: proof key, client, subject) on the same path;
 * 3. the hosted-OAuth ChatGPT client-assertion replay claim (`PinnedHostedVendorAuthentication`,
 *    `CustomerChannel.hostedReplayStore()`);
 * 4. the `openbank.mcp.customer.replay.store.up` probe — observability only, it gates nothing.
 * Agent sessions are Postgres, not Valkey; the staff `/mcp` limiter is in-process.
 *
 * Sabotage evidence (PR body): each must-refuse assertion here was run against a fail-OPEN variant
 * of its control and went red.
 */
@QuarkusTest
@TestProfile(McpCustomerChaosIT.Chaos::class)
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class McpCustomerChaosIT {

    /** Literals only: a profile loads in a different classloader from the test class (CLAUDE.md). */
    class Chaos : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = (
            ProductionListenerKeys.read() + mapOf(
                "quarkus.oidc.tenant-enabled" to "true",
                "quarkus.oidc.auth-server-url" to "",
                "quarkus.devservices.enabled" to "false",
                "quarkus.oidc.public-key" to OidcItKeys.publicKeyConfig("staff"),
                "quarkus.oidc.token.issuer" to "https://kc.test.example/realms/openbank",
                "quarkus.oidc.resolve-tenants-with-issuer" to "true",
                "quarkus.oidc.customers.tenant-enabled" to "true",
                // The customers tenant verifies against a JWKS it FETCHES (auth-server-url from
                // McpChaosTestResource), exactly as against Keycloak; only discovery is skipped.
                "quarkus.oidc.customers.discovery-enabled" to "false",
                "quarkus.oidc.customers.jwks-path" to "protocol/openid-connect/certs",
                "mcp.customer.enabled" to "true",
                "mcp.customer.shared-store" to "valkey",
                "mcp.customer.shared-store-timeout-ms" to "500",
                "mcp.customer.key-hmac-secret" to "mcp-chaos-it-hmac-secret-0123456789abcdef",
                "mcp.customer.issuer" to "https://kc.test.example/realms/openbank-customers",
                "mcp.customer.allowlist" to "classpath:test-mcp-client-allowlist.yaml",
            )
            ).flatMap { (k, v) -> listOf(k to v, "%test.$k" to v) }.toMap()

        override fun testResources(): List<QuarkusTestProfile.TestResourceEntry> =
            GatewayTls.resources + QuarkusTestProfile.TestResourceEntry(McpChaosTestResource::class.java)
    }

    @ConfigProperty(name = McpChaosTestResource.ADMIN_KEY)
    lateinit var proxyAdmin: String

    @ConfigProperty(name = McpChaosTestResource.JWKS_FILE_KEY)
    lateinit var jwksFile: String

    private val jwksFixture by lazy { ChaosJwks(Path.of(jwksFile)) }

    @Inject
    lateinit var channel: CustomerChannel

    @Inject
    lateinit var downstream: CustomerDownstream

    @Inject
    lateinit var redis: ReactiveRedisDataSource

    @BeforeEach
    fun seedHealthyReplayEpoch(): Unit = runBlocking {
        // This fixture tests transport faults after a healthy startup. The separate
        // ValkeyReplayFailoverIT exercises the nonce fence on a newly promoted store.
        val info = redis.execute("INFO", "replication").awaitSuspending().toString()
        val replicationId = checkNotNull(Regex("master_replid:(\\w+)").find(info)).groupValues[1]
        val keyVersion = checkNotNull(channel.valkeyReplayStore).keyVersion
        val result = redis.execute("SET", ValkeyDpopReplayStore.EPOCH_KEY, "$replicationId|0|$keyVersion")
            .awaitSuspending()
        check(result.toString() == "OK") { "Test Valkey did not accept the healthy replay epoch" }
    }

    private fun proxy(name: String): Proxy =
        proxyAdmin.split(":").let { (host, port) -> ToxiproxyClient(host, port.toInt()).getProxy(name) }

    // ---------------------------------------------------------------- Valkey -----------------------

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    fun `Valkey down - every customer method answers 503 within the store timeout and nothing is admitted`() {
        assertAdmitted(call(LIST))
        val valkey = proxy(McpChaosTestResource.VALKEY)
        try {
            valkey.disable()
            listOf(LIST, CALL, INITIALIZE).forEach { body ->
                val started = System.nanoTime()
                val r = call(body)
                assertStoreUnavailable(r, body)
                assertThat(elapsedMs(started)).describedAs(body).isLessThan(STORE_BOUND_MS)
            }
        } finally {
            valkey.enable()
        }
        assertRecovers { call(LIST) }
    }

    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    fun `Valkey hung - a store slower than its timeout is a 503 within the bound, then recovers`() {
        assertAdmitted(call(LIST))
        val valkey = proxy(McpChaosTestResource.VALKEY)
        val toxic = valkey.toxics().latency("mcp-chaos-valkey-hang", ToxicDirection.DOWNSTREAM, HANG_MS)
        try {
            val started = System.nanoTime()
            assertStoreUnavailable(call(CALL), CALL)
            assertThat(elapsedMs(started)).isLessThan(STORE_BOUND_MS)
        } finally {
            toxic.remove()
        }
        assertRecovers { call(LIST) }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun `Valkey down - the hosted-OAuth client assertion is refused, never authenticated`(): Unit = runBlocking {
        val store = channel.hostedReplayStore()
        val vendorKey = RsaJwkGenerator.generateJwk(RSA_BITS).apply {
            keyId = "chaos-vendor"
            algorithm = "RS256"
            use = "sig"
        }
        val jwks = JsonWebKeySet(vendorKey).toJson(JsonWebKey.OutputControlLevel.PUBLIC_ONLY).encodeToByteArray()
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jwks))
        val auth = PinnedHostedVendorAuthentication(jwks, digest, ObjectMapper(), store, Clock.systemUTC())
        fun assertion(): HostedVendorAuthentication.Credentials {
            val now = NumericDate.now()
            val claims = JwtClaims().apply {
                issuer = Vendor.CHATGPT.clientId
                subject = Vendor.CHATGPT.clientId
                setAudience("${HostedOAuthComplete.ISSUER}/token")
                issuedAt = now
                setExpirationTimeMinutesInTheFuture(0.5f)
                jwtId = UUID.randomUUID().toString()
            }
            val signed = JsonWebSignature().apply {
                keyIdHeaderValue = vendorKey.keyId
                algorithmHeaderValue = AlgorithmIdentifiers.RSA_USING_SHA256
                key = vendorKey.privateKey
                payload = claims.toJson()
            }.compactSerialization
            return HostedVendorAuthentication.Credentials(
                Vendor.CHATGPT.clientId,
                TokenAuthentication.PRIVATE_KEY_JWT,
                signed,
            )
        }

        assertThat(auth.authenticate(assertion())).describedAs("control: store up").isEqualTo(Vendor.CHATGPT)
        val valkey = proxy(McpChaosTestResource.VALKEY)
        try {
            valkey.disable()
            assertThat(auth.authenticate(assertion())).describedAs("store down must not authenticate").isNull()
        } finally {
            valkey.enable()
        }
    }

    // ------------------------------------------------------------- Keycloak / JWKS ------------------

    /**
     * One method, because the tenant's JWKS cache is the state under test. Designed behaviour: a key
     * the tenant already fetched keeps verifying while Keycloak is down (signature still checked, not
     * skipped); a key it has never seen is refused at the tenant with 401, fast, whether Keycloak is
     * down or hanging; once Keycloak is back the rotated key verifies again.
     */
    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `Keycloak unreachable - cached key still verifies, an unseen key is refused 401, rotation recovers`() {
        jwksFixture.publish(ChaosJwks.CURRENT)
        assertAdmitted(call(LIST, kid = ChaosJwks.CURRENT))
        val jwks = proxy(McpChaosTestResource.JWKS)
        try {
            jwks.disable()
            assertAdmitted(call(LIST, kid = ChaosJwks.CURRENT))
            val started = System.nanoTime()
            assertTenantRefused(call(LIST, kid = ChaosJwks.ROTATED))
            assertThat(elapsedMs(started)).isLessThan(JWKS_BOUND_MS)
        } finally {
            jwks.enable()
        }
        val toxic = jwks.toxics().latency("mcp-chaos-jwks-hang", ToxicDirection.DOWNSTREAM, HANG_MS)
        try {
            // The failed fetch while disconnected can throttle the first attempts. Wait for
            // an actual upstream request while the downstream latency is still installed.
            val before = jwksFixture.requestCount()
            val deadline = System.nanoTime() + JWKS_RECOVERY.toNanos()
            do {
                val started = System.nanoTime()
                assertTenantRefused(call(LIST, kid = ChaosJwks.ROTATED))
                assertThat(elapsedMs(started)).isLessThan(JWKS_BOUND_MS)
                if (jwksFixture.requestCount() > before) break
                Thread.sleep(POLL_MS)
            } while (System.nanoTime() < deadline)
            assertThat(jwksFixture.requestCount())
                .describedAs("at least one JWKS fetch reached the upstream stub with latency installed")
                .isGreaterThan(before)
        } finally {
            toxic.remove()
        }
        // Restoring proxy connectivity does not make an unpublished signing key valid.
        assertTenantRefused(call(LIST, kid = "chaos-forged"))

        // Await recovery within the test budget. The preceding attempt can leave the resolver throttled
        // until its configured 30 s refresh interval elapses.
        jwksFixture.publish(ChaosJwks.CURRENT, ChaosJwks.ROTATED)
        assertRecovers(JWKS_RECOVERY) { call(LIST, kid = ChaosJwks.ROTATED) }
    }

    // ------------------------------------------------------------- downstream latency ---------------

    /**
     * A slow balance-service: every customer read is bounded by the configured read timeout (5 s in
     * application.yaml, not overridden here) and fails as a transport error — never [DownstreamRefused],
     * which would drop the grant as if the customer's token had been refused. `CustomerReadTools` maps
     * the transport error to `Authorization unavailable` (unit-tested there).
     *
     * There is NO circuit breaker on these clients today (no `@CircuitBreaker` anywhere in the module,
     * although `CustomerRejectReason.CIRCUIT_OPEN` exists): every call during the outage pays the full
     * timeout. Reported on #16617 as a finding rather than asserted here as if it were designed.
     */
    @Test
    @Timeout(value = 90, unit = TimeUnit.SECONDS)
    fun `downstream latency - each read fails as a transport error within the read timeout, then recovers`() {
        val account = UUID.randomUUID()
        assertThat(downstream.balances("t", account).path("accountId").asText()).isEqualTo(account.toString())
        val balance = proxy(McpChaosTestResource.BALANCE)
        val toxic = balance.toxics().latency("mcp-chaos-balance-slow", ToxicDirection.DOWNSTREAM, SLOW_MS)
        try {
            repeat(2) {
                val started = System.nanoTime()
                val failure = catchThrowable { downstream.balances("t", account) }
                val took = elapsedMs(started)
                assertThat(failure).isNotNull().isNotInstanceOf(DownstreamRefused::class.java)
                assertThat(took).isLessThan(READ_TIMEOUT_MS + SLACK_MS)
            }
        } finally {
            toxic.remove()
        }
        val deadline = System.nanoTime() + RECOVERY.toNanos()
        while (true) {
            val ok = runCatching { downstream.balances("t", account) }.isSuccess
            if (ok) break
            assertThat(System.nanoTime()).describedAs("balance reads must recover").isLessThan(deadline)
            Thread.sleep(POLL_MS)
        }
    }

    // ------------------------------------------------------------- helpers --------------------------

    private fun call(body: String, kid: String = ChaosJwks.CURRENT): ExtractableResponse<Response> {
        val key = DpopTestProofs.newKey()
        val token = customerToken(kid, DpopTestProofs.jkt(key))
        return GatewayTls.spec("gateway").contentType("application/json")
            .header("Host", PUBLISHED_HOST)
            .header("Authorization", "DPoP $token")
            .header("DPoP", DpopTestProofs.proof(key, htu = DpopTestProofs.RESOURCE, token = token))
            .body(body)
            .post("/customer/mcp").then().extract()
    }

    /** Admitted = the branch answered JSON-RPC (200); with no delegation-service the grant lookup refuses. */
    private fun assertAdmitted(r: ExtractableResponse<Response>) {
        assertThat(r.statusCode()).describedAs(r.body().asString()).isEqualTo(200)
        assertThat(r.jsonPath().getString("jsonrpc")).isEqualTo("2.0")
    }

    /** CustomerChannelAdmission's store-unavailable refusal: 503, no challenge, no JSON-RPC result. */
    private fun assertStoreUnavailable(r: ExtractableResponse<Response>, what: String) {
        assertThat(r.statusCode()).describedAs("%s -> %s", what, r.body().asString()).isEqualTo(503)
        assertThat(r.header("WWW-Authenticate")).describedAs(what).isNull()
        assertThat(r.body().asString()).describedAs(what).doesNotContain("result").doesNotContain("tools")
    }

    /** Refused by the OIDC tenant itself, before the customer branch (which alone adds resource_metadata). */
    private fun assertTenantRefused(r: ExtractableResponse<Response>) {
        assertThat(r.statusCode()).describedAs(r.body().asString()).isEqualTo(401)
        assertThat(r.header("WWW-Authenticate").orEmpty()).doesNotContain("resource_metadata")
        assertThat(r.body().asString()).doesNotContain("result")
    }

    private fun assertRecovers(within: Duration = RECOVERY, attempt: () -> ExtractableResponse<Response>) {
        val deadline = System.nanoTime() + within.toNanos()
        var last = attempt()
        while (last.statusCode() != 200 && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MS)
            last = attempt()
        }
        assertAdmitted(last)
    }

    private fun customerToken(kid: String, jkt: String): String {
        val claims = JwtClaims()
        claims.setClaim("cnf", mapOf("jkt" to jkt))
        claims.issuer = DpopTestProofs.ISSUER
        claims.subject = "c0ffee00-0000-0000-0000-0000000000c7"
        claims.setAudience("openbank-mcp-service")
        claims.setStringClaim("azp", "mcp-local-test")
        claims.issuedAt = NumericDate.now()
        claims.setExpirationTimeMinutesInTheFuture(5f)
        val jws = JsonWebSignature()
        jws.payload = claims.toJson()
        jws.keyIdHeaderValue = kid
        jws.algorithmHeaderValue = AlgorithmIdentifiers.RSA_USING_SHA256
        jws.key = OidcItKeys.pair(kid).private
        return jws.compactSerialization
    }

    private fun elapsedMs(started: Long) = (System.nanoTime() - started) / 1_000_000

    private companion object {
        const val PUBLISHED_HOST = "mcp.test.example"
        const val LIST = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}"""
        const val CALL =
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_balance","arguments":{}}}"""
        const val INITIALIZE = """{"jsonrpc":"2.0","id":3,"method":"initialize","params":{}}"""

        /** 500 ms store timeout + request overhead; a fail-open or unbounded wait lands far above it. */
        const val STORE_BOUND_MS = 3_000L
        const val JWKS_BOUND_MS = 15_000L
        const val HANG_MS = 20_000L
        const val SLOW_MS = 15_000L
        const val READ_TIMEOUT_MS = 5_000L
        const val SLACK_MS = 2_000L
        const val POLL_MS = 250L
        const val RSA_BITS = 2048
        val RECOVERY: Duration = Duration.ofSeconds(20)

        /** application.yaml's forced-jwk-refresh-interval (30 s) plus margin; the old 10-minute default fails it. */
        val JWKS_RECOVERY: Duration = Duration.ofSeconds(45)
    }
}

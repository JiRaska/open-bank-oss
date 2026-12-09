// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.analytics.application.ErasureOutcome
import com.openbank.analytics.application.ErasureService
import com.openbank.analytics.application.mcp.McpChannel
import com.openbank.analytics.infrastructure.erasure.VaultCryptoErasure
import com.openbank.analytics.infrastructure.support.KGenericContainer
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.Optional
import java.util.UUID

/**
 * ADR-0384 D3 delivery check `PartyRefDerivationIT`, against a dev OpenBao with Transit:
 *  0. a derive-only lookup for a never-seen party creates no key;
 *  1. an ingest for P creates `analytics-mcp_party-<P>`;
 *  2. the stored ref equals a direct Transit HMAC under that key;
 *  3. erasure returns ERASED, not NO_BACKEND, and the key is gone;
 *  4. recomputing the HMAC is impossible;
 *  5. a new ingest for P yields `null` and leaves no key behind (the tombstone held).
 * Sabotage this test must catch: drop the tombstone read in VaultPartyRefDeriver (step 5 would
 * re-create a key); make `deriveExisting` create keys (step 0 would leave one behind).
 *
 * Image: `OB_IT_OPENBAO_IMAGE`, default `quay.io/openbao/openbao:2.7.1` (the gitops pin).
 */
@Tag("integration")
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PartyRefDerivationIT {

    companion object {
        private const val ROOT = "root-token-it"

        @Container
        @JvmStatic
        private val bao: KGenericContainer =
            KGenericContainer(System.getenv("OB_IT_OPENBAO_IMAGE") ?: "quay.io/openbao/openbao:2.7.1")
                .withCreateContainerCmdModifier { it.withEntrypoint("bao") }
                .withCommand("server", "-dev", "-dev-root-token-id=$ROOT", "-dev-listen-address=0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(
                    Wait.forHttp(
                        "/v1/sys/health",
                    ).forPort(8200).forStatusCode(200).withStartupTimeout(Duration.ofMinutes(3)),
                )
    }

    private val http = HttpClient.newHttpClient()
    private fun base() = "http://${bao.host}:${bao.getMappedPort(8200)}"

    private fun bao(method: String, path: String, body: String? = null): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("${base()}/v1/$path")).header("X-Vault-Token", ROOT)
            .method(
                method,
                body?.let {
                    HttpRequest.BodyPublishers.ofString(it)
                } ?: HttpRequest.BodyPublishers.noBody(),
            ).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private val tombstones = InMemoryErasedSubjects()
    private lateinit var shredder: VaultCryptoErasure
    private lateinit var deriver: VaultPartyRefDeriver
    private lateinit var erasure: ErasureService

    @BeforeAll
    fun wire() {
        val deadline = System.currentTimeMillis() + 30_000
        while (runCatching { bao("GET", "auth/token/lookup-self").statusCode() }.getOrDefault(0) != 200) {
            check(System.currentTimeMillis() < deadline) { "OpenBao root token never became valid" }
            Thread.sleep(250)
        }
        assertThat(bao("POST", "sys/mounts/transit", """{"type":"transit"}""").statusCode()).isIn(200, 204)
        shredder = VaultCryptoErasure().apply {
            url = base()
            token = Optional.of(ROOT)
            mount = "transit"
            keyPrefix = "analytics"
        }
        deriver = VaultPartyRefDeriver().apply {
            url = base()
            token = Optional.of(ROOT)
            mount = "transit"
            keyPrefix = "analytics"
            erasedSubjects = tombstones
            cryptoErasure = shredder
            mapper = ObjectMapper()
            clock = Clock.systemUTC()
        }
        erasure = ErasureService().apply {
            cryptoErasure = shredder
            clock = Clock.systemUTC()
            erasedSubjects = tombstones
            partyRefs = deriver
        }
    }

    private fun keyExists(party: String) = bao("GET", "transit/keys/${deriver.keyName(party)}").statusCode() == 200

    @Test
    fun `derive, erase, and stay unlinkable`() = runBlocking<Unit> {
        // 0. derive-only never creates a key.
        val q = UUID.randomUUID().toString()
        assertThat(deriver.deriveExisting(q)).isNull()
        assertThat(keyExists(q)).isFalse()

        // 1. ingest creates the key; 2. the ref is exactly Transit's HMAC under it.
        val p = UUID.randomUUID().toString()
        val ref = deriver.deriveOrCreate(p)
        assertThat(keyExists(p)).isTrue()
        assertThat(deriver.keyName(p)).isEqualTo("analytics-mcp_party-$p")
        val direct = bao(
            "POST",
            "transit/hmac/${deriver.keyName(p)}/sha2-256",
            """{"input":"${Base64.getEncoder().encodeToString(p.toByteArray())}"}""",
        ).body()
        val hex = Base64.getDecoder().decode(
            ObjectMapper().readTree(direct).path("data").path("hmac").asText().substringAfterLast(':'),
        )
            .joinToString("") { "%02x".format(it) }
        assertThat(ref).isEqualTo(hex).hasSize(64)
        assertThat(deriver.deriveExisting(p)).isEqualTo(ref)

        // 3. erasure of the channel subject is a real shred.
        val d = erasure.erase(McpChannel.SUBJECT_TYPE, p, "it")
        assertThat(d.outcome).isEqualTo(ErasureOutcome.ERASED)
        assertThat(keyExists(p)).isFalse()

        // 4. the HMAC can no longer be recomputed by anyone.
        assertThat(
            bao("POST", "transit/hmac/${deriver.keyName(p)}/sha2-256", """{"input":"eA=="}""").statusCode(),
        ).isNotIn(200, 204)

        // 5. a new event for P links to nobody and does not resurrect the key.
        assertThat(deriver.deriveOrCreate(p)).isNull()
        assertThat(deriver.deriveExisting(p)).isNull()
        assertThat(keyExists(p)).isFalse()
        assertThat(tombstones.isErased(McpChannel.SUBJECT_TYPE, p)).isTrue()
    }

    @Test
    fun `an ingest that races an erasure undoes the key it created`() = runBlocking<Unit> {
        val p = UUID.randomUUID().toString()
        // The erasure lands between the deriver's first tombstone read and its key creation.
        val racing = object : com.openbank.analytics.application.port.out.ErasedSubjects {
            var reads = 0
            override val durable = true
            override suspend fun isErased(aggregateType: String, subjectId: String) = (++reads > 1)
            override suspend fun record(aggregateType: String, subjectId: String) = Unit
        }
        val d = VaultPartyRefDeriver().apply {
            url = base()
            token = Optional.of(ROOT)
            mount = "transit"
            keyPrefix = "analytics"
            erasedSubjects = racing
            cryptoErasure = shredder
            mapper = ObjectMapper()
            clock = Clock.systemUTC()
        }
        assertThat(d.deriveOrCreate(p)).isNull()
        assertThat(keyExists(p)).isFalse()
    }
}

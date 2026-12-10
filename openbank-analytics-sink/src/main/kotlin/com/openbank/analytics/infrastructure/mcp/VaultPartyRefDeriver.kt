// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.analytics.application.mcp.McpChannel
import com.openbank.analytics.application.port.out.CryptoErasure
import com.openbank.analytics.application.port.out.ErasedSubjects
import com.openbank.analytics.application.port.out.PartyRefDeriver
import com.openbank.analytics.infrastructure.erasure.VaultTransitKeys
import com.openbank.libs.analytics.AggregateKey
import io.quarkus.arc.properties.IfBuildProperty
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Clock
import java.time.Duration
import java.util.Base64
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Vault/OpenBao Transit [PartyRefDeriver] (ADR-0384 D3). Bound with the same build property as
 * [com.openbank.analytics.infrastructure.erasure.VaultCryptoErasure], so a build can derive refs
 * exactly when it can also shred them — never one without the other.
 *
 * `party_ref` = lowercase hex of Transit `hmac/<key>/sha2-256` over the party id, under the key
 * `<prefix>-mcp_party-<partyId>`. The key never leaves Vault.
 *
 * **Erasure race, closed both ways.** Erasure writes the tombstone, then evicts this cache, then
 * destroys the key. Ingest checks the tombstone, creates the key, and checks the tombstone AGAIN:
 * an ingest that raced past the first check therefore sees the tombstone on the second one and
 * destroys the key it just (re)created. Without the second check a racing ingest would leave a
 * fresh key behind for an erased party — one the next derive-only lookup would happily use.
 */
@ApplicationScoped
@Alternative
@Priority(VaultPartyRefDeriver.PRIORITY)
@IfBuildProperty(name = "openbank.analytics.erasure.backend", stringValue = "vault")
open class VaultPartyRefDeriver : PartyRefDeriver {

    @ConfigProperty(name = "openbank.analytics.vault.url", defaultValue = "http://localhost:8200")
    lateinit var url: String

    // Optional<String>: an empty token must not throw SRCFG00040 at boot (CLAUDE.md pitfall).
    @ConfigProperty(name = "openbank.analytics.vault.token")
    lateinit var token: Optional<String>

    @ConfigProperty(name = "openbank.analytics.vault.transit-mount", defaultValue = "transit")
    lateinit var mount: String

    @ConfigProperty(name = "openbank.analytics.vault.key-prefix", defaultValue = "analytics")
    lateinit var keyPrefix: String

    @Inject lateinit var erasedSubjects: ErasedSubjects

    @Inject lateinit var cryptoErasure: CryptoErasure

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var clock: Clock

    private val log = Logger.getLogger(VaultPartyRefDeriver::class.java)
    private val http: HttpClient by lazy { HttpClient.newHttpClient() }

    /** partyId -> (ref, expiresAtMillis). In memory only: lost on restart, never outlives [CACHE_TTL]. */
    private val cache = ConcurrentHashMap<String, Pair<String, Long>>()

    override val available: Boolean = true

    override suspend fun deriveOrCreate(partyId: String): String? {
        val id = canonical(partyId)
        // Tombstone FIRST, cache second: a warm cache must never outlive an erasure.
        if (erasedSubjects.isErased(McpChannel.SUBJECT_TYPE, id)) {
            evict(id)
            return null
        }
        cached(id)?.let { return it }
        return create(id)
    }

    private suspend fun create(partyId: String): String? {
        val name = keyName(partyId)
        val (status, body) = vaultRequest("POST", "$mount/keys/$name", "{}")
        check(status in HTTP_OK) { "Vault transit key creation failed: HTTP $status ${body.take(ERROR_BODY_CHARS)}" }
        if (erasedSubjects.isErased(McpChannel.SUBJECT_TYPE, partyId)) {
            // Lost the race against an erasure: undo the key we just created, link nothing.
            cryptoErasure.erase(AggregateKey(McpChannel.SUBJECT_TYPE, partyId))
            return null
        }
        val ref = hmac(name, partyId)
        remember(partyId, ref)
        // Re-check after caching: an erasure that landed during the HMAC must not leave a live entry.
        if (erasedSubjects.isErased(McpChannel.SUBJECT_TYPE, partyId)) {
            evict(partyId)
            return null
        }
        return ref
    }

    override suspend fun deriveExisting(partyId: String): String? {
        val id = canonical(partyId)
        if (erasedSubjects.isErased(McpChannel.SUBJECT_TYPE, id)) return null
        cached(id)?.let { return it }
        val name = keyName(id)
        val (status, body) = vaultRequest("GET", "$mount/keys/$name", null)
        if (status == HTTP_NOT_FOUND ||
            (status == HTTP_BAD_REQUEST && body.contains("no existing key", ignoreCase = true))
        ) {
            return null
        }
        check(status in HTTP_OK) { "Vault transit key read failed: HTTP $status ${body.take(ERROR_BODY_CHARS)}" }
        return hmac(name, id)
    }

    override fun evict(partyId: String) {
        cache.remove(canonical(partyId))
    }

    internal fun keyName(partyId: String): String =
        VaultTransitKeys.keyName(keyPrefix, AggregateKey(McpChannel.SUBJECT_TYPE, canonical(partyId)))

    /** Non-UUIDs are refused outright: there is no second spelling a key could hide under. */
    private fun canonical(partyId: String): String = UUID.fromString(partyId).toString()

    private suspend fun hmac(name: String, partyId: String): String {
        val input = Base64.getEncoder().encodeToString(partyId.toByteArray(StandardCharsets.UTF_8))
        val (status, body) = vaultRequest("POST", "$mount/hmac/$name/sha2-256", """{"input":"$input"}""")
        check(status in HTTP_OK) { "Vault transit hmac failed: HTTP $status ${body.take(ERROR_BODY_CHARS)}" }
        val tagged = mapper.readTree(body).path("data").path("hmac").asText()
        // "vault:v1:<base64>" -> hex. The key version is dropped on purpose: keys are never rotated
        // (a rotation would split one party across two refs), and the column stays a fixed 64 chars.
        val b64 =
            tagged.substringAfterLast(':').takeIf { it.isNotBlank() } ?: error("Vault hmac response carried no hmac")
        return Base64.getDecoder().decode(b64).joinToString("") { "%02x".format(it) }
    }

    private fun cached(partyId: String): String? {
        val hit = cache[partyId] ?: return null
        if (hit.second > clock.millis()) return hit.first
        cache.remove(partyId, hit)
        return null
    }

    private fun remember(partyId: String, ref: String) {
        cache[partyId] = ref to clock.millis() + CACHE_TTL.toMillis()
    }

    /** One Vault HTTP call -> (status, body). `open` so tests stub it without a server. */
    protected open suspend fun vaultRequest(method: String, path: String, body: String?): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val publisher = body?.let { HttpRequest.BodyPublishers.ofString(it, StandardCharsets.UTF_8) }
                ?: HttpRequest.BodyPublishers.noBody()
            val request = HttpRequest.newBuilder(URI.create("${url.trimEnd('/')}/v1/$path"))
                .header("X-Vault-Token", token.orElse(""))
                .header("Content-Type", "application/json")
                .method(method, publisher)
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            log.debugf(
                "vault %s %s -> %d",
                method,
                path.substringBefore("/keys/").substringBefore("/hmac/"),
                response.statusCode(),
            )
            response.statusCode() to response.body()
        }

    companion object {
        const val PRIORITY = 100
        private val HTTP_OK = 200..299
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_BAD_REQUEST = 400
        private const val ERROR_BODY_CHARS = 200

        /** ADR-0384 D3: no cache may outlive a key by more than this. */
        val CACHE_TTL: Duration = Duration.ofMinutes(15)
    }
}

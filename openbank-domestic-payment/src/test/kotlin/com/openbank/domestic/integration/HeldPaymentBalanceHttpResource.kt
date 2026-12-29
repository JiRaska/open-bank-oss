// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.integration

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class AccountAnswer(val status: Int, val json: String, val delayMs: Long = 0)

/** HTTP seam for the held payment's real account client, including its bearer token exchange. */
class HeldPaymentBalanceHttpResource : QuarkusTestResourceLifecycleManager {
    private var server: HttpServer? = null

    override fun start(): Map<String, String> {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/token") { exchange ->
            exchange.reply(200, """{"access_token":"$TOKEN","token_type":"Bearer","expires_in":300}""")
        }
        http.createContext("/api/v1/accounts/") { exchange ->
            val accountId = exchange.requestURI.path.removePrefix("/api/v1/accounts/")
                .takeIf { it.endsWith("/balance") }
                ?.removeSuffix("/balance")
                ?.let(UUID::fromString)
            val account = accounts[exchange.requestURI.path.substringAfterLast('/')]
            when {
                account != null -> {
                    Thread.sleep(account.delayMs)
                    exchange.reply(account.status, account.json)
                }
                accountId == null || exchange.requestMethod != "GET" -> exchange.reply(404, "{}")
                exchange.requestHeaders.getFirst("Authorization") != "Bearer $TOKEN" -> exchange.reply(401, "{}")
                else -> {
                    hits.computeIfAbsent(accountId) { AtomicInteger() }.incrementAndGet()
                    if (accountId in unavailable) {
                        exchange.reply(503, "{}")
                    } else {
                        val available = balances[accountId] ?: DEFAULT_AVAILABLE
                        exchange.reply(
                            200,
                            """{"accountId":"$accountId","currencyCode":"CZK","availableBalance":$available}""",
                        )
                    }
                }
            }
        }
        http.createContext("/api/v1/accounts/iban/") { exchange ->
            val iban = exchange.requestURI.path.substringAfterLast('/')
            ibanLookups.computeIfAbsent(iban) { AtomicInteger() }.incrementAndGet()
            val accountId = accountsByIban[iban]
            when {
                ibanLookupDown.get() -> exchange.reply(503, "{}")
                accountId == null -> exchange.reply(404, """{"code":"ACCOUNT_NOT_FOUND"}""")
                else -> exchange.reply(
                    200,
                    """{"id":"$accountId","partyId":"${UUID.randomUUID()}","standing":{"mayDebit":true,"mayCredit":true}}""",
                )
            }
        }
        http.start()
        server = http
        val base = "http://127.0.0.1:${http.address.port}"
        return listOf("", "m2m.").flatMap { client ->
            listOf(
                "quarkus.oidc-client.${client}auth-server-url" to base,
                "quarkus.oidc-client.${client}discovery-enabled" to "false",
                "quarkus.oidc-client.${client}token-path" to "/token",
            )
        }.toMap() + mapOf(
            "quarkus.rest-client.account-service.url" to base,
        )
    }

    private fun HttpExchange.reply(status: Int, json: String) {
        use {
            requestBody.readAllBytes()
            val bytes = json.toByteArray()
            responseHeaders.add("Content-Type", "application/json")
            sendResponseHeaders(status, bytes.size.toLong())
            responseBody.write(bytes)
        }
    }

    override fun stop() {
        server?.stop(0)
    }

    companion object {
        private const val TOKEN = "held-payment-balance-test-token"
        private val DEFAULT_AVAILABLE = BigDecimal("10000000")
        private val hits = ConcurrentHashMap<UUID, AtomicInteger>()
        val balances = ConcurrentHashMap<UUID, BigDecimal>()

        /** What `GET /accounts/{id}` answers, by id; any other id is a 404 without a code. */
        val accounts = ConcurrentHashMap<String, AccountAnswer>()
        val unavailable: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

        /** The accounts this bank holds; any other IBAN is answered 404. */
        val accountsByIban = ConcurrentHashMap<String, UUID>()
        val ibanLookupDown = AtomicBoolean(false)
        private val ibanLookups = ConcurrentHashMap<String, AtomicInteger>()

        fun ibanLookups(iban: String): Int = ibanLookups[iban]?.get() ?: 0

        fun anyIbanLookup(): Boolean = ibanLookups.isNotEmpty()

        fun calls(accountId: UUID): Int = hits[accountId]?.get() ?: 0

        fun reset() {
            hits.clear()
            balances.clear()
            accounts.clear()
            unavailable.clear()
            accountsByIban.clear()
            ibanLookupDown.set(false)
            ibanLookups.clear()
        }
    }
}

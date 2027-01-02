// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.it

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Lending, party and fx on one local port. The same book is served for every date. */
class SourceStubs : QuarkusTestResourceLifecycleManager {
    private var server: HttpServer? = null

    override fun start(): Map<String, String> {
        val http = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        http.createContext("/", ::answer)
        http.executor = Executors.newFixedThreadPool(THREADS)
        http.start()
        server = http
        val url = "http://localhost:${http.address.port}"
        return listOf("lending-service", "party-service", "fx-service")
            .associate { "quarkus.rest-client.$it.url" to url } +
            mapOf(
                "openbank.anacredit.loan-book.enabled" to "true",
                "openbank.anacredit.loan-book.facts-since" to "2026-08-01",
                "quarkus.oidc-client.client-enabled" to "true",
                "quarkus.oidc-client.auth-server-url" to url,
                "quarkus.oidc-client.discovery-enabled" to "false",
                "quarkus.oidc-client.token-path" to "/token",
            )
    }

    override fun stop() {
        server?.stop(0)
    }

    private fun answer(exchange: HttpExchange) {
        val path = exchange.requestURI.path
        val query = exchange.requestURI.query.orEmpty()
        val body = when {
            path == "/token" -> """{"access_token":"stub","token_type":"Bearer","expires_in":300}"""

            path == "/api/v1/lending/loan-book" && lendingUp -> {
                val asOf = query.substringAfter("asOf=")
                beforeBook()
                """{"asOf":"$asOf","loans":[${loans.joinToString()}]}"""
            }

            path.startsWith("/api/v1/parties/") -> when (path.substringAfterLast('/')) {
                COMPANY -> """{"partyType":"COMPANY","legalName":"not read"}"""
                PERSON -> """{"partyType":"INDIVIDUAL"}"""
                else -> null
            }

            path == "/api/v1/fx/rates/EUR/CZK" && "source=CNB" in query -> {
                val day = LocalDate.parse(query.substringAfter("asOf="))
                """{"midRate":25.00,"validFrom":"${day.atStartOfDay(ZoneId.of("Europe/Prague")).toInstant()}"}"""
            }

            else -> null
        }
        val bytes = (body ?: "{}").toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    companion object {
        private const val THREADS = 8
        const val COMPANY = "11111111-1111-4111-8111-111111111111"
        const val PERSON = "22222222-2222-4222-8222-222222222222"

        val loans = CopyOnWriteArrayList<String>()

        /** Runs before a book is served, on one of several threads, so a test can hold two captures together. */
        @Volatile
        var beforeBook: () -> Unit = {}

        @Volatile
        var lendingUp = true

        fun loan(id: String, debtor: String, stage: String?) = """{"loanId":"$id","counterpartyRef":"$debtor",
            "currency":"CZK","outstandingPrincipal":1000000.00,"disbursedOn":"2026-01-15","maturityDate":"2028-01-15","status":"ACTIVE",
            "remainingInstallments":[{"number":3,"dueDate":"2026-02-15","principal":40000.00,"interest":2500.25}],
            "assessmentAtAsOf":${stage?.let { """{"stage":"$it","daysPastDue":0}""" }}}"""
    }
}

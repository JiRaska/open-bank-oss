// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.psd2.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * account-, party-, sca- and domestic-payment behind one port, with the rules a payment relies on: the
 * challenge is spent once and only for what it was raised for, and one key pays once. The contracts
 * themselves are pinned by the pact tests.
 */
class PaymentUpstreams : QuarkusTestResourceLifecycleManager {
    private val json = jacksonObjectMapper()
    private var server: HttpServer? = null

    override fun start(): Map<String, String> {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.executor = Executors.newFixedThreadPool(THREADS)
        val base = "http://127.0.0.1:${http.address.port}"
        http.createContext("/") { exchange ->
            val text = exchange.requestBody.readAllBytes().decodeToString()
            val body = if (text.startsWith("{")) json.readTree(text) else json.createObjectNode()
            val key = exchange.requestHeaders.getFirst("Idempotency-Key")
            val (status, answer) = synchronized(STATE) { answer(base, exchange.requestURI.path, key, body) }
            val bytes = answer.toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        server = http
        return listOf("account-service", "party-service", "sca-service", "domestic-payment", "consent-service")
            .associate { "quarkus.rest-client.$it.url" to base } + mapOf(
            "quarkus.oidc-client.auth-server-url" to "$base/realms/openbank",
            "quarkus.oidc-client.m2m.auth-server-url" to "$base/realms/openbank",
        )
    }

    override fun stop() {
        server?.stop(0)
    }

    private fun answer(base: String, path: String, key: String?, body: JsonNode): Pair<Int, String> = when {
        path.endsWith("/.well-known/openid-configuration") ->
            200 to """{"issuer":"$base/realms/openbank","token_endpoint":"$base/realms/openbank/token"}"""
        path.endsWith("/token") -> 200 to """{"access_token":"it-token","token_type":"Bearer","expires_in":300}"""
        path.startsWith("/api/v1/accounts/") && path.endsWith("/$DEBTOR") ->
            200 to """{"id":"$ACCOUNT","accountNumber":"$DEBTOR","partyId":"$PARTY","currencyCode":"CZK",
                "accountType":"CURRENT","status":"${STATE["account.status"] ?: "ACTIVE"}",
                "standing":{"mayDebit":${STATE["account.mayDebit"] ?: "true"},"mayCredit":true}}"""
        path == "/api/v1/parties/$PARTY/payer-name" -> 200 to """{"legalName":"Synthetic Payer"}"""
        path == "/api/v1/sca/challenges" -> raise(body)
        path.startsWith("/api/v1/sca/challenges/") -> spend(path.removeSuffix("/consume").substringAfterLast('/'), body)
        path.endsWith("/validate") -> 200 to """{"valid":true}"""
        path.startsWith("/api/v1/domestic-payments") -> rail(path, key, body)
        else -> 404 to "{}"
    }

    private fun rail(path: String, key: String?, body: JsonNode): Pair<Int, String> = when {
        path == "/api/v1/domestic-payments" -> pay(checkNotNull(key), body)
        path.startsWith("/api/v1/domestic-payments/third-party/") -> find(path.substringAfterLast('/'))
        else ->
            200 to """{"id":"${path.substringAfterLast('/')}","status":"${STATE["rail.status"] ?: "SETTLED"}",
                "updatedAt":"2026-01-01T00:00:00Z","aggregateRevision":7}"""
    }

    private fun raise(body: JsonNode): Pair<Int, String> {
        val linking = body.path("dynamicLinkingData")
        val id = linking.path("approvalRequestId").asText().replaceBefore(':', "").drop(1)
        STATE["challenge.$id"] = listOf("approvalRequestId", "amount", "currency", "creditorIban", "payloadSha256")
            .joinToString("|") { linking.path(it).asText() }
        return 201 to """{"id":"$id","status":"PENDING"}"""
    }

    private fun spend(id: String, body: JsonNode): Pair<Int, String> {
        val stated = listOf("approvalRequestId", "amount", "currency", "creditor", "payloadSha256")
            .joinToString("|") { body.path(it).asText() }
        return when {
            STATE["challenge.$id"] != stated -> 409 to "{}"
            STATE["decision"] == "REFUSED" -> 400 to """{"code":"VALIDATION_ERROR"}"""
            STATE["decision"] != "APPROVED" -> 400 to """{"code":"SCA_CHALLENGE_PENDING"}"""
            STATE.putIfAbsent("spent.$id", "true") != null -> 409 to "{}"
            else -> 200 to """{"id":"$id","status":"COMPLETED","consumedAt":"2026-01-01T00:00:00Z"}"""
        }
    }

    private fun find(initiation: String): Pair<Int, String> {
        val made = "paid.psd2-payment:$initiation" in STATE
        return 200 to if (made) """{"outcome":"FOUND","paymentId":"$initiation"}""" else """{"outcome":"UNKNOWN"}"""
    }

    /** Books the payment even when told to lose the answer: that is what an unknown result means. */
    private fun pay(key: String, body: JsonNode): Pair<Int, String> {
        STATE["order"] = body.toString()
        if (STATE.putIfAbsent("paid.$key", "true") == null) {
            val paid = (STATE["rail.total"] ?: "0").toBigDecimal() + body.path("amount").decimalValue()
            // The JSON tree reads 250.00 as 250.0; more than two decimal places throws.
            STATE["rail.total"] = paid.setScale(2).toPlainString()
        }
        if (STATE.remove("rail.loseAnswer") != null) return 503 to "{}"
        return 201 to """{"id":"${key.substringAfter(':')}","status":"RECEIVED"}"""
    }

    companion object {
        const val DEBTOR = "CZ6508000000192000145399"
        const val CREDITOR = "CZ4501000000000123456788"
        const val PARTY = "a0000000-0000-4000-8000-000000000001"
        const val ACCOUNT = "a0000000-0000-4000-8000-000000000002"
        private const val THREADS = 8

        val STATE = JvmTestState("payment")

        fun order(amount: String = "250.00") = """{"debtorAccount":{"iban":"$DEBTOR"},
            "instructedAmount":{"currency":"CZK","amount":$amount},"creditorAccount":{"iban":"$CREDITOR"},
            "creditorName":"Synthetic Payee","variableSymbol":"123"}"""
    }
}

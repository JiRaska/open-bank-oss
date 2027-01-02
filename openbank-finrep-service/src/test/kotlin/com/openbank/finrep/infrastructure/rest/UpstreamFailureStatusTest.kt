// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.infrastructure.rest

import com.openbank.libs.security.Roles
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.RestAssured.given
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.SoftAssertions
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.ConcurrentHashMap

/**
 * A fault in ledger, lending or the risk engine must never look like a mistake of the caller. Driven
 * over HTTP on purpose: the status is chosen by the shared exception mappers, which a test of one
 * adapter does not see.
 */
@QuarkusTest
@QuarkusTestResource(UpstreamFailureStatusTest.UpstreamStubs::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "reporting-operator", roles = [Roles.OPERATOR])
class UpstreamFailureStatusTest {
    @ConfigProperty(name = "quarkus.rest-client.lending-service.url")
    lateinit var stubUrl: String

    @BeforeEach
    fun `every service answers completely`() {
        answers(LEDGER, TRIAL_BALANCE)
        answers(LENDING, EXPOSURES)
        answers(MOVEMENTS, ALLOWANCE)
        answers(RUNS, RUN_LIST)
        answers(CAPITAL, CAPITAL_RESULT)
        answers(LIQUIDITY, LIQUIDITY_RESULT)
    }

    @Test
    fun `complete answers render the templates`() = softly {
        for (path in listOf(
            F18,
            F01,
            C02,
            C72,
        )) {
            assertThat(given().get(path).statusCode()).describedAs(path).isEqualTo(OK)
        }
    }

    @Test
    fun `a lending answer that cannot be used is a bad gateway`() = softly {
        val unusable = mapOf(
            "missing count" to EXPOSURES.replace("\"unassessedLoans\":0,", ""),
            "missing classification" to EXPOSURES.replace("\"forborne\":false,", ""),
            "missing text field" to EXPOSURES.replace("\"currency\":\"CZK\",", ""),
            "unknown stage" to EXPOSURES.replace("STAGE_2", "STAGE_4"),
            "another date" to EXPOSURES.replace("2026-06-30", "2026-05-31"),
            "not JSON" to "<html>",
            "JSON null" to "null",
            "empty" to "",
        )
        unusable.forEach { (case, body) ->
            assertThat(body).describedAs(case).isNotEqualTo(EXPOSURES)
            answers(LENDING, body)
            assertFailure("lending: $case", F18, BAD_GATEWAY, "LENDING_ANSWER_UNUSABLE")
        }
    }

    @Test
    fun `allowance movements are served and compared with the ledger`() {
        answers(LEDGER, YEAR_TO_DATE)
        val tied = given().get(F1201)
        assertThat(tied.statusCode).isEqualTo(OK)
        assertThat(tied.path<List<Any>>("cells")).hasSize(21)
        assertThat(tied.path<Any>("cells.find { it.rowRef == 'r0250' && it.colRef == 'c0100' }.value").toString())
            .startsWith("-10")
        assertThat(tied.path<List<String>>("dataGaps.code")).noneMatch { it.endsWith("NOT_TIED_TO_LEDGER") }
        assertThat(given().get(F1202).path<List<Any>>("cells")).hasSize(6)

        answers(LEDGER, YEAR_TO_DATE.replace("\"net\":-10", "\"net\":-12").replace("\"net\":10", "\"net\":12"))
        val untied = given().get(F1201)
        assertThat(untied.statusCode).isEqualTo(OK)
        assertThat(untied.path<List<String>>("dataGaps.code"))
            .contains("ALLOWANCE_CLOSING_NOT_TIED_TO_LEDGER", "ALLOWANCE_MOVEMENT_NOT_TIED_TO_LEDGER")
    }

    @Test
    fun `allowance movements that cannot be used are a bad gateway and never a zero`() = softly {
        answers(LEDGER, YEAR_TO_DATE)
        val unusable = mapOf(
            "missing count" to ALLOWANCE.replace("\"unassessedLoans\":0,", ""),
            "missing amount" to ALLOWANCE.replace("\"writeOff\":0,", ""),
            "unknown stage" to ALLOWANCE.replace("\"stage\":\"STAGE_2\"", "\"stage\":\"STAGE_4\""),
            "does not add up" to ALLOWANCE.replace("\"closing\":10", "\"closing\":11"),
            "another period" to ALLOWANCE.replace("2026-01-01", "2026-02-01"),
            "no transfers" to ALLOWANCE.replace("\"transfers\"", "\"others\""),
            "empty" to "",
        )
        for ((case, body) in unusable) {
            assertThat(body).describedAs(case).isNotEqualTo(ALLOWANCE)
            answers(MOVEMENTS, body)
            for (path in listOf(F1201, F1202)) {
                assertFailure("movements: $case, $path", path, BAD_GATEWAY, "LENDING_ANSWER_UNUSABLE")
            }
        }
        answers(MOVEMENTS, ALLOWANCE)
        answers(LEDGER, TRIAL_BALANCE)
        assertFailure("no year-to-date window", F1201, BAD_GATEWAY, "LEDGER_ANSWER_UNUSABLE")
        answers(LEDGER, DETAIL, CONFLICT)
        assertFailure("month not attested", F1201, CONFLICT, "LEDGER_PERIOD_NOT_ATTESTED")
    }

    @Test
    fun `a ledger answer that cannot be used is a bad gateway`() = softly {
        answers(LEDGER, TRIAL_BALANCE)
        assertFailure("no year-to-date window", F02, BAD_GATEWAY, "LEDGER_ANSWER_UNUSABLE")
        assertFailure(
            "no year-to-date window, live",
            "$F02&evidence=LIVE_PREVIEW",
            BAD_GATEWAY,
            "LEDGER_ANSWER_UNUSABLE",
        )
        answers(LEDGER, """{"period":"MONTH:2026-06","balanced":true}""")
        assertFailure("no lines", F01, BAD_GATEWAY, "LEDGER_ANSWER_UNUSABLE")
        answers(LEDGER, "")
        assertFailure("empty", F01, BAD_GATEWAY, "LEDGER_ANSWER_UNUSABLE")
        assertFailure("empty list", "/api/v1/finrep/periods", BAD_GATEWAY, "LEDGER_ANSWER_UNUSABLE")
        answers(LEDGER, "<html>")
        assertFailure("not JSON", "/api/v1/finrep/periods", BAD_GATEWAY, "LEDGER_ANSWER_UNUSABLE")
    }

    @Test
    fun `a risk-engine answer that cannot be used is a bad gateway`() = softly {
        answers(CAPITAL, CAPITAL_RESULT.replace("2026-06-30", "not-a-date"))
        assertFailure("capital: unreadable date", C02, BAD_GATEWAY, "RISK_ENGINE_ANSWER_UNUSABLE")
        answers(CAPITAL, CAPITAL_RESULT.replace("\"totalRwa\":0", "\"totalRwa\":500"))
        assertFailure("capital: classes do not sum", C02, BAD_GATEWAY, "RISK_ENGINE_ANSWER_UNUSABLE")
        answers(LIQUIDITY, LIQUIDITY_RESULT.replace("\"level1\":0", "\"level1\":500"))
        assertFailure("liquidity: lines do not sum", C72, BAD_GATEWAY, "RISK_ENGINE_ANSWER_UNUSABLE")
        answers(LIQUIDITY, LIQUIDITY_RESULT.replace("2026-06-30", "not-a-date"))
        assertFailure("liquidity: unreadable date", C72, BAD_GATEWAY, "RISK_ENGINE_ANSWER_UNUSABLE")
    }

    @Test
    fun `an error status is a bad gateway and not the caller's error`() = softly {
        for (status in listOf(400, 401, 403, 404, 422, 500)) {
            for ((service, path, code) in services) {
                answers(service, DETAIL, status)
                assertFailure("$service answered $status", path, BAD_GATEWAY, "${code}_ANSWER_UNUSABLE")
                `every service answers completely`()
            }
        }
    }

    @Test
    fun `no answer is unavailable`() = softly {
        for ((service, path, code) in services) {
            answers(service, "", NO_ANSWER)
            assertFailure("$service gave no answer", path, UNAVAILABLE, "${code}_READ_UNAVAILABLE")
            `every service answers completely`()
        }
    }

    @Test
    fun `a period without attested evidence stays a conflict`() = softly {
        answers(LEDGER, DETAIL, CONFLICT)

        for (path in listOf(F01, F02, "/api/v1/corep/templates/C_01.00?asOf=2026-06-30", PREFLIGHT)) {
            assertFailure("ledger refused $path", path, CONFLICT, "LEDGER_PERIOD_NOT_ATTESTED")
        }
    }

    @Test
    fun `an answer that is not JSON at all is a bad gateway`() = softly {
        for ((service, path, code) in services) {
            answers(service, "<html>", HTML)
            assertFailure("$service answered with a page", path, BAD_GATEWAY, "${code}_ANSWER_UNUSABLE")
            `every service answers completely`()
        }
    }

    @Test
    fun `a failed read leaves a submission a draft`() = softly {
        val submissions = "/api/v1/finrep/submissions"
        val id = given().contentType("application/json")
            .body("""{"templateId":"F01.01","referencePeriod":"2024-06-30","revision":1}""")
            .post(submissions).path<String>("id")
        val failures = listOf(
            Triple(CONFLICT, CONFLICT, "LEDGER_PERIOD_NOT_ATTESTED"),
            Triple(INTERNAL_ERROR, BAD_GATEWAY, "LEDGER_ANSWER_UNUSABLE"),
            Triple(NO_ANSWER, UNAVAILABLE, "LEDGER_READ_UNAVAILABLE"),
        )
        for ((ledgerStatus, status, code) in failures) {
            answers(LEDGER, DETAIL, ledgerStatus)
            val response = given().post("$submissions/$id/package")
            assertThat(response.statusCode).describedAs(code).isEqualTo(status)
            assertThat(response.asString()).contains("\"$code\"")
            assertThat(given().get("$submissions/$id").path<String>("state")).describedAs(code).isEqualTo("DRAFT")
        }
    }

    /** Every case is reported, not just the first one. */
    private fun softly(checks: SoftAssertions.() -> Unit) = SoftAssertions.assertSoftly(checks)

    /** Over HTTP: the test and its resource may live in different class loaders and share no state. */
    private fun answers(service: String, body: String, status: Int = OK) {
        val uri = URI("$stubUrl/stub/$service/$status")
        val response = HttpClient.newHttpClient()
            .send(HttpRequest.newBuilder(uri).PUT(BodyPublishers.ofString(body)).build(), BodyHandlers.discarding())
        assertThat(response.statusCode()).isEqualTo(OK)
    }

    private fun SoftAssertions.assertFailure(case: String, path: String, status: Int, code: String) {
        val response = given().get(path)
        val body = response.asString()

        assertThat(response.statusCode).describedAs(case).isEqualTo(status)
        assertThat(body).describedAs(case).contains("\"$code\"")
            .doesNotContain("internal detail", "omitted", "STAGE_4", "not-a-date", "sum to")
    }

    class UpstreamStubs : QuarkusTestResourceLifecycleManager {
        private lateinit var server: HttpServer
        private val answers = ConcurrentHashMap<String, Pair<Int, String>>()

        override fun start(): Map<String, String> {
            server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/v1/data/openbank/rest/allow") { it.respond("""{"result":true}""") }
            server.createContext("/token") {
                it.respond("""{"access_token":"stub","token_type":"Bearer","expires_in":300}""")
            }
            server.createContext("/api/v1/ledger/periods") { it.respondAs(LEDGER) }
            server.createContext("/api/v1/lending/reporting/exposure-quality") { it.respondAs(LENDING) }
            server.createContext("/api/v1/lending/reporting/allowance-movements") { it.respondAs(MOVEMENTS) }
            server.createContext("/api/v1/risk/snapshots") { it.respondAs(RUNS) }
            server.createContext("/api/v1/risk/snapshots/run-1/capital") { it.respondAs(CAPITAL) }
            server.createContext("/api/v1/risk/snapshots/run-1/liquidity") { it.respondAs(LIQUIDITY) }
            server.createContext("/stub/") { exchange ->
                val body = exchange.requestBody.readAllBytes().decodeToString()
                val (service, status) = exchange.requestURI.path.removePrefix("/stub/").split('/')
                answers[service] = status.toInt() to body
                exchange.respond("{}")
            }
            server.start()
            val url = "http://127.0.0.1:${server.address.port}"
            return mapOf(
                "opa.url" to url,
                "opa.timeout-ms" to "3000",
                "quarkus.oidc-client.client-enabled" to "false",
                "quarkus.oidc-client.m2m.auth-server-url" to url,
                "quarkus.oidc-client.m2m.discovery-enabled" to "false",
                "quarkus.oidc-client.m2m.token-path" to "/token",
                "quarkus.rest-client.ledger-service.url" to url,
                "quarkus.rest-client.lending-service.url" to url,
                "quarkus.rest-client.risk-engine.url" to url,
                "openbank.finrep.lending.enabled" to "true",
                "openbank.finrep.risk-engine.enabled" to "true",
            )
        }

        override fun stop() {
            if (this::server.isInitialized) server.stop(0)
        }

        private fun HttpExchange.respondAs(service: String) {
            val (status, body) = answers[service] ?: (NO_ANSWER to "")
            when (status) {
                NO_ANSWER -> close()
                HTML -> respond(body, OK, "text/html")
                else -> respond(body, status)
            }
        }
    }

    private companion object {
        const val OK = 200
        const val CONFLICT = 409
        const val BAD_GATEWAY = 502
        const val UNAVAILABLE = 503
        const val INTERNAL_ERROR = 500
        const val NO_ANSWER = 0
        const val HTML = 1 // status 200 with a page instead of JSON

        const val LEDGER = "ledger"
        const val LENDING = "lending"
        const val MOVEMENTS = "lending-movements"
        const val RUNS = "risk-runs"
        const val CAPITAL = "risk-capital"
        const val LIQUIDITY = "risk-liquidity"

        const val F01 = "/api/v1/finrep/templates/F01.01?asOf=2026-06-30"
        const val PREFLIGHT = "/api/v1/finrep/templates/F01.01/xbrl-csv/preflight?asOf=2026-06-30"
        const val F02 = "/api/v1/finrep/templates/F02.00?asOf=2026-06-30"
        const val F18 = "/api/v1/finrep/templates/F18.00?asOf=2026-06-30"
        const val F1201 = "/api/v1/finrep/templates/F12.01?asOf=2026-06-30"
        const val F1202 = "/api/v1/finrep/templates/F12.02?asOf=2026-06-30"
        const val C02 = "/api/v1/corep/templates/C_02.00?asOf=2026-06-30"
        const val C72 = "/api/v1/corep/templates/C_72.00?asOf=2026-06-30"

        val services = listOf(
            Triple(LEDGER, F01, "LEDGER"),
            Triple(LEDGER, "/api/v1/finrep/periods", "LEDGER"),
            Triple(LENDING, F18, "LENDING"),
            Triple(MOVEMENTS, F1202, "LENDING"),
            Triple(RUNS, C02, "RISK_ENGINE"),
            Triple(CAPITAL, C02, "RISK_ENGINE"),
            Triple(LIQUIDITY, C72, "RISK_ENGINE"),
        )

        const val DETAIL = """{"message":"internal detail of the service"}"""
        const val TRIAL_BALANCE = """{"period":"MONTH:2026-06","balanced":true,"lines":[]}"""
        const val EXPOSURES = """{"asOf":"2026-06-30","cycleStatus":"COMPLETE","unassessedLoans":0,
            "loansWithForeignCurrencySecurity":0,"reschedulesWithoutMeasure":0,"lines":[{"currency":"CZK",
            "stage":"STAGE_2","daysPastDue":40,"forborne":false,"nonPerformingBeforeForbearance":null,
            "nonPerformingSinceForbearance":false,"demonstrationModel":false,"outstandingPrincipal":10.5,
            "expectedCreditLoss":1,"collateralReceived":0,"guaranteesReceived":0}]}"""
        const val ALLOWANCE = """{"from":"2026-01-01","to":"2026-06-30","cycleStatus":"COMPLETE",
            "unassessedLoans":0,"endedLoansWithoutRelease":0,"loansWithModelChange":0,"loansModified":0,
            "loansOnDemonstrationModel":0,"lines":[{"currency":"CZK","stage":"STAGE_2","opening":0,"origination":7,
            "firstAssessment":0,"creditRiskChange":3,"derecognition":0,"writeOff":0,"closing":10}],"transfers":[
            {"currency":"CZK","fromStage":"STAGE_1","toStage":"STAGE_2","loans":1,"outstandingPrincipal":50}]}"""

        /** One answer for both ledger reads of F 12.01: nothing before January, so balance and movement agree. */
        val YEAR_TO_DATE = """{"period":"MONTH:2026-06","balanced":true,"from":"2026-01-01","to":"2026-06-30",
            "sourcePeriods":[${(1..6).joinToString { "\"MONTH:2026-0$it\"" }}],
            "sourceContentHashes":[${(1..6).joinToString { "\"${"a".repeat(64)}\"" }}],"lines":[
            {"code":"1400","type":"ASSET","net":-10,"currency":"CZK"},
            {"code":"5000","type":"EXPENSE","net":10,"currency":"CZK"}]}"""
        const val RUN_LIST = """{"runs":[{"id":"run-1","asOf":"2026-06-30",
            "recordedAt":"2026-07-01T00:00:00Z","status":"TIED_OUT"}]}"""
        private const val RESULT = """"runId":"run-1","asOf":"2026-06-30","parameterSetId":"eu-crr3-sa",
            "parameterSetVersion":"1","provenance":"synthetic","unclassified":[]"""
        private const val CAPITAL_CZK = """{"currency":"CZK","classes":[],"totalRwa":0}"""
        const val CAPITAL_RESULT = """{$RESULT,"currencies":[$CAPITAL_CZK],"total":$CAPITAL_CZK}"""
        private const val LCR_CZK = """{"currency":"CZK","lcr":{"hqla":{"lines":[],
            "level1":0,"level2a":0,"level2b":0}}}"""
        const val LIQUIDITY_RESULT = """{$RESULT,"currencies":[$LCR_CZK],"total":$LCR_CZK}"""

        fun HttpExchange.respond(json: String, status: Int = OK, type: String = "application/json") {
            requestBody.use { it.readAllBytes() }
            val body = json.toByteArray()
            responseHeaders.set("Content-Type", type)
            sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
            responseBody.use { it.write(body) }
        }
    }
}

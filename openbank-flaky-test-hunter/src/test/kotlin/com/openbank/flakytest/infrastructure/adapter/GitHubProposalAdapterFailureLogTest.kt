// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.

package com.openbank.flakytest.infrastructure.adapter

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.flakytest.domain.model.FindingSeverity
import com.openbank.flakytest.domain.model.FlakyTestCheckType
import com.openbank.flakytest.domain.model.FlakyTestFinding
import com.openbank.flakytest.infrastructure.config.FlakyTestHunterConfig
import com.openbank.flakytest.infrastructure.config.WriterBaseRef
import com.openbank.libs.security.EgressResolver
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import java.util.logging.SimpleFormatter

/** Exercises transport and parsing failures through the real HTTP client and an in-JVM server. */
class GitHubProposalAdapterFailureLogTest {

    private var server: HttpServer? = null
    private val requestsSeen = AtomicInteger(0)
    private val objectMapper = ObjectMapper()
    private val capturedLogs = mutableListOf<LogRecord>()
    private val captureHandler = object : Handler() {
        override fun publish(record: LogRecord) {
            capturedLogs += record
        }

        override fun flush() = Unit
        override fun close() = Unit
    }
    private val adapterLogger = Logger.getLogger(GitHubProposalAdapter::class.java.name)
    private var previousLogLevel: Level? = null

    @BeforeEach
    fun attachLogCapture() {
        previousLogLevel = adapterLogger.level
        adapterLogger.level = Level.ALL
        adapterLogger.addHandler(captureHandler)
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
        adapterLogger.removeHandler(captureHandler)
        adapterLogger.level = previousLogLevel
    }

    private val finding = FlakyTestFinding(
        id = "abcdef1234567890",
        checkType = FlakyTestCheckType.RUNBLOCKING_UNIT_MISSING,
        severity = FindingSeverity.CRITICAL,
        detectedAt = Instant.now(),
        title = "SomeTest.kt:12 uses an unsafe coroutine test form",
        component = "openbank-flaky-test-hunter/src/test/kotlin/com/openbank/flakytest/SomeTest.kt",
        filePath = "openbank-flaky-test-hunter/src/test/kotlin/com/openbank/flakytest/SomeTest.kt",
        rawMetricValue = BigDecimal.ONE,
        threshold = BigDecimal.ZERO,
    )

    private fun startStub(responseBody: String = "{}"): String {
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/") { ex: HttpExchange ->
            requestsSeen.incrementAndGet()
            respond(ex, responseBody)
        }
        srv.start()
        server = srv
        return "http://stub.test:${srv.address.port}"
    }

    private fun respond(ex: HttpExchange, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun adapterFor(baseUrl: String): GitHubProposalAdapter {
        val config = mockk<FlakyTestHunterConfig> {
            every { githubApiUrl() } returns baseUrl
            every { githubRepo() } returns "test-owner/test-repo"
            every { githubToken() } returns Optional.of("fine-grained-test-token")
            every { writerBaseRef() } returns WriterBaseRef.MAIN
        }
        val adapter = GitHubProposalAdapter(config)
        adapter.objectMapper = objectMapper
        adapter.allowedHosts = listOfNotNull(server?.let { "stub.test:${it.address.port};http;private" })
        adapter.resolver = EgressResolver { listOf(InetAddress.getLoopbackAddress()) }
        return adapter
    }

    private fun assertSafeExceptionFailureLog(stage: String, category: String, vararg forbidden: String) {
        val rendered = capturedLogs.joinToString("\n") { SimpleFormatter().format(it) }
        assertThat(capturedLogs.filter { it.message.contains("GitHub API request failed") }).hasSize(1)
        assertThat(rendered)
            .contains("stage=$stage", "category=$category")
            .doesNotContain(
                "GitHub development PR failed",
                "GitHub tracking issue failed",
                "fine-grained-test-token",
                "Bearer",
                "Authorization",
                "customer-pii@example.test",
                *forbidden,
            )
        assertThat(capturedLogs).allMatch { it.thrown == null }
    }

    @Test
    fun `egress denial logs only the failed stage and a safe transport category`() {
        val port = startStub().substringAfterLast(':')
        val baseUrl = "http://evil.test:$port"
        val adapter = adapterFor(baseUrl)

        val prUrl = runBlocking { adapter.openProposalPr(finding, "add-explicit-unit-return-type") }

        assertThat(prUrl).isNull()
        assertThat(requestsSeen.get()).isZero()
        assertSafeExceptionFailureLog("get_file", "transport", baseUrl, "evil.test", "EgressPolicy")
    }

    @Test
    fun `connection failure logs only the failed stage and a safe transport category`() {
        val baseUrl = startStub()
        server?.stop(0)
        val adapter = adapterFor(baseUrl)

        val prUrl = runBlocking { adapter.openProposalPr(finding, "add-explicit-unit-return-type") }

        assertThat(prUrl).isNull()
        assertThat(requestsSeen.get()).isZero()
        assertSafeExceptionFailureLog(
            "get_file",
            "transport",
            baseUrl,
            "stub.test",
            "Connection refused",
            "ConnectException",
        )
    }

    @Test
    fun `malformed successful response logs only its stage and a safe parsing category`() {
        val malformed = "not-json-customer-pii@example.test"
        val baseUrl = startStub(malformed)
        val adapter = adapterFor(baseUrl)
        val ticketFinding = finding.copy(
            checkType = FlakyTestCheckType.TEST_COUNT_DRIFT,
            component = "openbank-ledger-service",
            filePath = "openbank-ledger-service/build/test-results/test",
        )

        val url = runBlocking { adapter.openTicket(ticketFinding, "diagnosis-customer-pii@example.test") }

        assertThat(url).isNull()
        assertThat(requestsSeen.get()).isEqualTo(1)
        assertSafeExceptionFailureLog(
            "ticket_lookup",
            "invalid_response",
            malformed,
            "JsonProcessingException",
            "JsonParseException",
            "Unexpected character",
        )
    }
}

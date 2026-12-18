// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.integration

import com.openbank.finrep.application.port.out.SupervisorySubmissionRepository
import com.openbank.finrep.application.port.out.TransportResult
import com.openbank.finrep.application.usecase.SubmissionTransmitter
import com.openbank.finrep.domain.model.TransportOutcome
import com.openbank.finrep.infrastructure.transport.DryRunSupervisoryReturnTransport
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured
import io.restassured.module.kotlin.extensions.Extract
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.mutiny.coroutines.asUni
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * A live regulator adapter called twice is a double filing. Two parallel submits of one APPROVED
 * return must reach the transport exactly once (the APPROVED -> SUBMITTING claim), and two parallel
 * opens of one revision must answer 201 + 200 over a single row, never a 500.
 *
 * The transport is slow on purpose (TRANSMIT_MILLIS), so both requests are in flight together.
 */
@QuarkusTest
class SupervisorySubmissionConcurrencyIT {
    private val path = "/api/v1/finrep/submissions"
    private val transportCalls = AtomicInteger()

    @Inject
    lateinit var repository: SupervisorySubmissionRepository

    @Inject
    lateinit var transmitter: SubmissionTransmitter

    @BeforeEach
    fun mocks() {
        SubmissionDoubles.install()

        val transport = mockk<DryRunSupervisoryReturnTransport>()
        every { transport.name } returns "slow-test"
        coEvery { transport.transmit(any()) } coAnswers {
            transportCalls.incrementAndGet()
            delay(TRANSMIT_MILLIS)
            TransportResult(TransportOutcome.SUBMITTED, reference = "REF-1")
        }
        QuarkusMock.installMockForType(transport, DryRunSupervisoryReturnTransport::class.java)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `two parallel submits call the transport exactly once`() {
        val id: String = Given {
            contentType("application/json")
            body("""{"templateId":"F01.01","referencePeriod":"2026-09-30","revision":1}""")
        } When { post(path) } Then { statusCode(201) } Extract { path("id") }
        Given { this } When { post("$path/$id/package") } Then { statusCode(200) }
        SecondPersonApproval.approve(id)

        val statuses = parallel(2) { RestAssured.given().post("$path/$id/submit").statusCode }

        assertThat(transportCalls.get()).isEqualTo(1)
        assertThat(statuses).containsAnyOf(200).doesNotContain(500)
        assertThat(statuses.filter { it != 200 }).allMatch { it == 409 }
        assertThat(
            count("select count(*) from finrep_submission_attempt where submission_id = '$id'::uuid"),
        ).isEqualTo(1)
        assertThat(
            count("select count(*) from finrep_submission where id = '$id'::uuid and state = 'SUBMITTED'"),
        ).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a stale read cannot overwrite a newer package with a validation failure`() {
        val id: String = Given {
            contentType("application/json")
            body("""{"templateId":"F01.02","referencePeriod":"2026-09-30","revision":5}""")
        } When { post(path) } Then { statusCode(201) } Extract { path("id") }
        val stale = requireNotNull(onVertx { repository.findById(java.util.UUID.fromString(id)) })
        Given { this } When { post("$path/$id/package") } Then { statusCode(200) }

        val lateFailure = stale.validationFailed(
            listOf(com.openbank.finrep.domain.model.ValidationFailure("LATE", "stale request")),
            "operator",
            java.time.Instant.now(),
        )
        val written = onVertx { repository.transition(stale, lateFailure) }

        assertThat(written).isFalse()
        assertThat(
            count("select count(*) from finrep_submission where id = '$id'::uuid and state = 'PACKAGED'"),
        ).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `a stale read cannot replace a newer validation failure`() {
        val id: String = Given {
            contentType("application/json")
            body("""{"templateId":"F01.02","referencePeriod":"2026-09-30","revision":6}""")
        } When { post(path) } Then { statusCode(201) } Extract { path("id") }
        val uuid = java.util.UUID.fromString(id)
        fun failure(rule: String, at: String) = Pair(
            listOf(com.openbank.finrep.domain.model.ValidationFailure(rule, "blocked")),
            java.time.Instant.parse(at),
        )
        val draft = requireNotNull(onVertx { repository.findById(uuid) })
        val (first, firstAt) = failure("FIRST", "2026-10-01T08:00:00Z")
        val firstFailure = draft.validationFailed(first, "operator", firstAt)
        assertThat(onVertx { repository.transition(draft, firstFailure) }).isTrue()

        val stale = requireNotNull(onVertx { repository.findById(uuid) })
        val (second, secondAt) = failure("SECOND", "2026-10-01T08:05:00Z")
        val newer = stale.validationFailed(second, "operator", secondAt)
        assertThat(onVertx { repository.transition(stale, newer) }).isTrue()
        val (late, lateAt) = failure("LATE", "2026-10-01T08:06:00Z")
        val lateFailure = stale.validationFailed(late, "operator", lateAt)
        assertThat(onVertx { repository.transition(stale, lateFailure) }).isFalse()

        assertThat(
            count(
                "select count(*) from finrep_submission where id = '$id'::uuid " +
                    "and validation_failures like '%SECOND%'",
            ),
        ).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `two parallel opens of one revision never answer 500 and leave one row`() {
        val body = """{"templateId":"F01.03","referencePeriod":"2026-09-30","revision":7}"""
        val statuses = parallel(2) {
            RestAssured.given().contentType("application/json").body(body).post(path).statusCode
        }

        assertThat(statuses).containsExactlyInAnyOrder(201, 200)
        assertThat(
            count("select count(*) from finrep_submission where template_id = 'F01.03' and revision = 7"),
        ).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `two parallel acknowledgements settle once - the loser gets 409, not a silent overwrite`() {
        val id = submitted("F01.04")
        val bodies = listOf(
            """{"accepted":true,"reference":"ACK-A"}""",
            """{"accepted":false,"reference":"ACK-B","message":"rejected"}""",
        )
        val next = AtomicInteger()
        val statuses = parallel(2) {
            RestAssured.given().contentType("application/json").body(bodies[next.getAndIncrement()])
                .post("$path/$id/acknowledgement").statusCode
        }

        assertThat(statuses).containsExactlyInAnyOrder(200, 409)
        assertThat(
            count(
                "select count(*) from finrep_submission_attempt where submission_id = '$id'::uuid " +
                    "and transport = 'supervisor-acknowledgement'",
            ),
        ).isEqualTo(1)
        // The settled state and the single evidence row describe the SAME acknowledgement.
        assertThat(
            count(
                "select count(*) from finrep_submission s join finrep_submission_attempt a " +
                    "on a.submission_id = s.id and a.transport = 'supervisor-acknowledgement' " +
                    "where s.id = '$id'::uuid and a.transport_reference = s.ack_reference " +
                    "and s.state in ('ACKNOWLEDGED', 'REJECTED')",
            ),
        ).isEqualTo(1)
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `concurrent attempt writes are numbered under the row lock and none is lost`() {
        val id = submitted("F01.05")
        val submission = requireNotNull(onVertx { repository.findById(java.util.UUID.fromString(id)) })
        val writers = 8
        parallel(writers) {
            onVertx {
                repository.appendAttempt(
                    transmitter.attempt(
                        submission,
                        "late-result-test",
                        TransportOutcome.UNKNOWN,
                        null,
                        "late result",
                        "operator",
                        java.time.Instant.now(),
                    ),
                )
            }
            0
        }

        assertThat(count("select count(*) from finrep_submission_attempt where submission_id = '$id'::uuid"))
            .isEqualTo(writers + 1)
        assertThat(
            count(
                "select count(distinct attempt_no) from finrep_submission_attempt " +
                    "where submission_id = '$id'::uuid and attempt_no between 1 and ${writers + 1}",
            ),
        ).isEqualTo(writers + 1)
    }

    private fun submitted(templateId: String): String {
        val id: String = Given {
            contentType("application/json")
            body("""{"templateId":"$templateId","referencePeriod":"2026-09-30","revision":1}""")
        } When { post(path) } Then { statusCode(201) } Extract { path("id") }
        Given { this } When { post("$path/$id/package") } Then { statusCode(200) }
        SecondPersonApproval.approve(id)
        Given { this } When { post("$path/$id/submit") } Then { statusCode(200) }
        return id
    }

    /** Runs a suspend repository call on a Vert.x context, as a real request would. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> onVertx(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        val context = Vertx.currentContext()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context2: CoroutineContext, block: Runnable) {
                context.runOnContext { block.run() }
            }
        }
        CoroutineScope(dispatcher).async { block() }.asUni()
    }

    private fun parallel(n: Int, call: () -> Int): List<Int> {
        val start = CountDownLatch(1)
        val futures = (1..n).map {
            CompletableFuture.supplyAsync {
                start.await()
                call()
            }
        }
        start.countDown()
        return futures.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
    }

    private fun count(sql: String): Int {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        ).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
            }
        }
    }

    private companion object {
        const val TRANSMIT_MILLIS = 1500L
        const val WAIT_SECONDS = 30L
    }
}

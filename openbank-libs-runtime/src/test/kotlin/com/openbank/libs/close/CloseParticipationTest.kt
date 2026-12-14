// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.close

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger

class CloseParticipationTest {

    @Test
    fun `original constructor descriptors including Kotlin defaults still link`() {
        val day = LocalDate.of(2026, 11, 8)
        val integer = Int::class.javaPrimitiveType!!
        val original = CloseParticipationReport::class.java.getConstructor(
            LocalDate::class.java,
            CloseOutcome::class.java,
            integer,
            integer,
            String::class.java,
        ).newInstance(day, CloseOutcome.RAN, 2, 3, null)
        assertThat(original.journalsPosted).isEqualTo(2)
        assertThat(original.exercisedJobs).isEmpty()
        val defaults = CloseParticipationReport::class.java.getConstructor(
            LocalDate::class.java,
            CloseOutcome::class.java,
            integer,
            integer,
            String::class.java,
            integer,
            Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"),
        ).newInstance(day, CloseOutcome.RAN, 0, 0, null, 28, null)
        assertThat(defaults.itemsProcessed).isZero()
        assertThat(defaults.sourceRunId).isNull()
    }

    @Test
    fun `original copy descriptors retain source evidence including Kotlin default calls`() {
        val original = CloseParticipationReport(
            LocalDate.of(2026, 11, 8),
            CloseOutcome.RAN,
            2,
            3,
            null,
            setOf("accrual"),
            "source-receipt",
        )
        val integer = Int::class.javaPrimitiveType!!
        val copied = CloseParticipationReport::class.java.getMethod(
            "copy",
            LocalDate::class.java,
            CloseOutcome::class.java,
            integer,
            integer,
            String::class.java,
        ).invoke(original, original.businessDate, CloseOutcome.RAN, 2, 3, "retained") as CloseParticipationReport
        assertThat(copied.exercisedJobs).containsExactly("accrual")
        assertThat(copied.sourceRunId).isEqualTo("source-receipt")
        val defaultCopy = CloseParticipationReport::class.java.getDeclaredMethod(
            "copy\$default", CloseParticipationReport::class.java, LocalDate::class.java,
            CloseOutcome::class.java, integer, integer, String::class.java, integer, Any::class.java,
        ).invoke(null, original, null, null, 0, 0, null, 31, null) as CloseParticipationReport
        assertThat(defaultCopy).isEqualTo(original)
        assertThat(defaultCopy.sourceRunId).isEqualTo("source-receipt")
    }

    @Test
    fun `reporting revisits the previous calendar month including leap February`() {
        assertThat(CloseParticipationAssembler.reportingFrom(LocalDate.of(2026, 11, 8), 3))
            .isEqualTo(LocalDate.of(2026, 10, 1))
        assertThat(CloseParticipationAssembler.reportingFrom(LocalDate.of(2024, 3, 31), 3))
            .isEqualTo(LocalDate.of(2024, 2, 1))
    }

    @Test
    fun `reporting preserves a longer configured recovery window and rejects nonpositive windows`() {
        val today = LocalDate.of(2026, 11, 8)
        assertThat(CloseParticipationAssembler.reportingFrom(today, 75)).isEqualTo(today.minusDays(75))
        for (lookback in listOf(0L, -1L)) {
            assertThatThrownBy { CloseParticipationAssembler.reportingFrom(today, lookback) }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessage("lookbackDays must be positive")
        }
    }

    @Test
    fun `incomplete source identity is stable across retries and ordering and separate from successful work`() {
        val facts = listOf("accrual:pending", "capitalization:pending")
        val first = CloseParticipationAssembler.incomplete(day, "due work remains", facts)
        val retry = CloseParticipationAssembler.incomplete(day, "due work remains", facts)
        val reordered = CloseParticipationAssembler.incomplete(day, "due work remains", facts.reversed())
        val changed = CloseParticipationAssembler.incomplete(day, "due work remains", facts + "new-intent")
        val completed = CloseParticipationAssembler.assemble(day, setOf("accrual"), listOf(run("accrual", 1, 0)))!!

        assertThat(first.outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(first.reason).isEqualTo("due work remains")
        assertThat(first.journalsPosted).isZero()
        assertThat(first.itemsProcessed).isZero()
        assertThat(first.exercisedJobs).isEmpty()
        assertThat(first.sourceRunId).matches("[a-f0-9]{64}")
        assertThat(retry).isEqualTo(first)
        assertThat(reordered).isEqualTo(first)
        assertThat(changed.sourceRunId).isNotEqualTo(first.sourceRunId)
        assertThat(completed.sourceRunId).isNotEqualTo(first.sourceRunId)
    }

    @Test
    fun `source identity is stable across retries and run ordering but changes for new persisted work`() {
        val a = run("accrual", 10, 0)
        val b = run("capitalization", 4, 4)
        val first = CloseParticipationAssembler.assemble(day, setOf(a.job, b.job), listOf(a, b))!!
        val replay = CloseParticipationAssembler.assemble(day, setOf(b.job, a.job), listOf(b, a))!!
        val newer = CloseParticipationAssembler.assemble(
            day,
            setOf(a.job, b.job),
            listOf(a.copy(completedAt = at.plusSeconds(1)), b),
        )!!
        assertThat(first.sourceRunId).matches("[a-f0-9]{64}")
        assertThat(replay.sourceRunId).isEqualTo(first.sourceRunId)
        assertThat(newer.sourceRunId).isNotEqualTo(first.sourceRunId)
        val implicitSkip = CloseParticipationAssembler.assemble(day, emptySet(), emptyList())!!
        val literalSkip = CloseParticipationAssembler.assemble(day, emptySet(), emptyList(), skipReason = "null")!!
        assertThat(implicitSkip.sourceRunId).isNotEqualTo(literalSkip.sourceRunId)
    }

    private val day = LocalDate.of(2026, 10, 1)
    private val at = Instant.parse("2026-10-02T01:30:00Z")

    private fun run(job: String, items: Int, journals: Int, refused: Int = 0, reason: String? = null) =
        CloseJobRun(day, job, items, journals, refused, reason, at)

    @Test
    fun `a due job with no run means the day is NOT reported`() {
        val report = CloseParticipationAssembler.assemble(
            day,
            expectedJobs = setOf("accrual", "capitalization"),
            runs = listOf(run("accrual", items = 10, journals = 0)),
        )
        assertThat(report).isNull()
    }

    @Test
    fun `every due job ran - RAN with summed counts, a run for another day does not count`() {
        val report = CloseParticipationAssembler.assemble(
            day,
            expectedJobs = setOf("accrual", "capitalization"),
            runs = listOf(
                run("accrual", items = 10, journals = 0),
                run("capitalization", items = 4, journals = 4),
                CloseJobRun(day.plusDays(1), "accrual", 99, 99, 0, null, at),
            ),
        )
        assertThat(
            report,
        ).usingRecursiveComparison().ignoringFields("sourceRunId").isEqualTo(
            CloseParticipationReport(
                day,
                CloseOutcome.RAN,
                journalsPosted = 4,
                itemsProcessed = 14,
                exercisedJobs = setOf("accrual", "capitalization"),
            ),
        )
    }

    @Test
    fun `an empty successful sweep cannot attest an exercised monthly job`() {
        val report = CloseParticipationAssembler.assemble(
            day,
            setOf("capitalization"),
            listOf(run("capitalization", 0, 0)),
        )!!
        assertThat(report.outcome).isEqualTo(CloseOutcome.RAN)
        assertThat(report.exercisedJobs).isEmpty()
    }

    @Test
    fun `a closed-day refusal makes the day REFUSED with the job and reason`() {
        val report = CloseParticipationAssembler.assemble(
            day,
            expectedJobs = setOf("capitalization"),
            runs = listOf(run("capitalization", items = 1, journals = 1, refused = 3, reason = "day is LOCKED")),
        )!!
        assertThat(report.outcome).isEqualTo(CloseOutcome.REFUSED)
        assertThat(report.journalsPosted).isZero()
        assertThat(report.reason).contains("capitalization: 3 posting(s) refused").contains("day is LOCKED")
    }

    @Test
    fun `nothing due is SKIPPED with a reason`() {
        val report = CloseParticipationAssembler.assemble(day, emptySet(), emptyList(), skipReason = "crons off")!!
        assertThat(report.outcome).isEqualTo(CloseOutcome.SKIPPED)
        assertThat(report.reason).isEqualTo("crons off")
    }

    @Test
    fun `a non-RAN report without a reason cannot exist`() {
        assertThatThrownBy { CloseParticipationReport(day, CloseOutcome.SKIPPED) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `only a 409 carrying the closed-day code is a closed-day rejection`() {
        assertThat(AccountingDayClosed.isClosedDayRejection(409, """{"code":"ACCOUNTING_DAY_CLOSED"}""")).isTrue()
        assertThat(AccountingDayClosed.isClosedDayRejection(409, """{"error":"duplicate"}""")).isFalse()
        assertThat(AccountingDayClosed.isClosedDayRejection(400, "ACCOUNTING_DAY_CLOSED")).isFalse()
    }

    @Test
    fun `reporter isolates ordinary delivery failure and does not resend a delivered report`() {
        val calls = AtomicInteger()
        var fail = true
        val registry = SimpleMeterRegistry()
        val reporter = CloseParticipationReporter("interest", { _, _ ->
            calls.incrementAndGet()
            if (fail) Uni.createFrom().failure(IllegalStateException("ledger down")) else Uni.createFrom().item(Unit)
        }, registry)
        val report = CloseParticipationReport(day, CloseOutcome.RAN, 1, 1)

        assertThat(reporter.report(report).await().atMost(Duration.ofSeconds(1))).isFalse()
        fail = false
        assertThat(reporter.report(report).await().atMost(Duration.ofSeconds(1))).isTrue()
        assertThat(reporter.report(report).await().atMost(Duration.ofSeconds(1))).isTrue()

        assertThat(calls.get()).describedAs("the third, identical report is not re-sent").isEqualTo(2)
        assertThat(
            registry.counter(
                CloseParticipationReporter.METRIC,
                "participant",
                "interest",
                "outcome",
                "ran",
                "delivered",
                "false",
            )
                .count(),
        ).isEqualTo(1.0)
    }

    @Test
    fun `reporter propagates cancellation and fatal errors without counting delivery failures`() {
        val registry = SimpleMeterRegistry()
        val report = CloseParticipationReport(day, CloseOutcome.RAN, 1, 1)
        listOf(CancellationException("cancelled"), AssertionError("fatal")).forEach { failure ->
            val reporter = CloseParticipationReporter("interest", { _, _ ->
                Uni.createFrom().failure(failure)
            }, registry)
            var observed: Throwable? = null

            reporter.report(report).onFailure().recoverWithItem { thrown: Throwable ->
                observed = thrown
                false
            }.await().atMost(Duration.ofSeconds(1))

            assertThat(observed).isSameAs(failure)
        }
        assertThat(registry.find(CloseParticipationReporter.METRIC).counters()).isEmpty()
    }

    @Test
    fun `a ledger 409 (clock skew) is a failed delivery that is retried, never cached`() {
        val calls = AtomicInteger()
        var conflict = true
        val reporter = CloseParticipationReporter("interest", { _, _ ->
            calls.incrementAndGet()
            if (conflict) {
                Uni.createFrom().failure(jakarta.ws.rs.ClientErrorException(409))
            } else {
                Uni.createFrom().item(Unit)
            }
        }, null)
        val report = CloseParticipationReport(day, CloseOutcome.RAN, 1, 1)

        assertThat(reporter.report(report).await().atMost(Duration.ofSeconds(1)))
            .describedAs("not delivered - the tick reports it as not accepted, so liveness is not refreshed")
            .isFalse()
        conflict = false
        assertThat(reporter.report(report).await().atMost(Duration.ofSeconds(1)))
            .describedAs("the identical report is sent again on the next tick")
            .isTrue()
        assertThat(calls.get()).isEqualTo(2)
    }
}

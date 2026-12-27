// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.persistence

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.psd2.application.port.out.FundsCheck
import com.openbank.psd2.application.port.out.FundsCheckLedger
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.util.UUID

/**
 * [FundsCheckLedger] on PostgreSQL. The window is measured on the DATABASE clock, as for AIS. `@Startup`, so
 * that both counters exist from the start and the first increase is seen.
 */
@Startup
@ApplicationScoped
class PgFundsCheckLedger(private val pool: PgPool, private val limits: FundsCheckLimits, registry: MeterRegistry) :
    FundsCheckLedger {

    private val questionsReached = reached(registry, "questions")
    private val refusalsReached = reached(registry, "refusals")

    override suspend fun ask(check: FundsCheck): UUID? {
        val id = Ids.newId()
        val step = locked(check) { connection, window ->
            if (window.questions >= limits.questions || window.narrowing >= limits.narrowingRefusals) {
                done(Step(allowed = false))
            } else {
                connection.preparedQuery(ASK).execute(Tuple.of(id, check.consentId, check.tppId, check.amount))
                    .map { Step(allowed = true, last = window.questions + 1 == limits.questions) }
            }
        }
        if (step.last) report(questionsReached, "questions", check)
        return id.takeIf { step.allowed }
    }

    override suspend fun answer(question: UUID, check: FundsCheck, covered: Boolean): Boolean {
        val step = locked(check) { connection, window ->
            if (window.narrowing >= limits.narrowingRefusals) {
                // A "yes" is withheld too: answering only one of the two would tell them apart.
                done(Step(allowed = false))
            } else {
                val narrowing = !covered && (window.lowestRefused == null || check.amount < window.lowestRefused)
                connection.preparedQuery(ANSWER).execute(Tuple.of(question, covered, narrowing))
                    .map { Step(allowed = true, last = narrowing && window.narrowing + 1 == limits.narrowingRefusals) }
            }
        }
        if (step.last) report(refusalsReached, "refusals", check)
        return step.allowed
    }

    /** Runs [work] with the last 24 hours of this consent, one request at a time. */
    private suspend fun locked(check: FundsCheck, work: (SqlConnection, Window) -> Uni<Step>): Step =
        pool.withTransaction { connection ->
            // Two statements, so the window holds every row written before the lock was granted.
            connection.preparedQuery(LOCK).execute(Tuple.of("funds|${check.consentId}"))
                .chain { _ -> connection.preparedQuery(WINDOW).execute(Tuple.of(check.consentId)) }
                .map { rows ->
                    rows.first().let {
                        Window(it.getInteger("questions"), it.getInteger("narrowing"), it.getBigDecimal("lowest"))
                    }
                }
                .chain { window -> work(connection, window) }
        }.awaitSuspending()

    private fun done(step: Step): Uni<Step> = Uni.createFrom().item(step)

    /** Counted once per consent and window, when the last permitted step is taken. */
    private fun report(counter: Counter, limit: String, check: FundsCheck) {
        counter.increment()
        LOG.warnf("Funds confirmation: the limit of %s is reached, consent %s", limit, check.consentId)
    }

    private fun reached(registry: MeterRegistry, limit: String): Counter =
        Counter.builder("openbank.psd2.funds.confirmation.limit.reached").tag("limit", limit).register(registry)

    private data class Window(val questions: Int, val narrowing: Int, val lowestRefused: BigDecimal?)

    private data class Step(val allowed: Boolean, val last: Boolean = false)

    private companion object {
        val LOG: Logger = Logger.getLogger(PgFundsCheckLedger::class.java)

        const val LOCK = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($1, 0))"

        const val WINDOW = """
            SELECT count(*)::integer AS questions,
                   (count(*) FILTER (WHERE narrowing))::integer AS narrowing,
                   min(amount) FILTER (WHERE NOT covered) AS lowest
            FROM funds_check
            WHERE consent_id = $1 AND asked_at > clock_timestamp() - INTERVAL '24 hours'
        """

        const val ASK = """
            INSERT INTO funds_check (id, consent_id, tpp_id, amount, asked_at)
            VALUES ($1, $2, $3, $4, clock_timestamp())
        """

        const val ANSWER = "UPDATE funds_check SET covered = $2, narrowing = $3 WHERE id = $1"
    }
}

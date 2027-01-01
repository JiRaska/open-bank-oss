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

    override suspend fun ask(check: FundsCheck): Boolean {
        val step = locked(check) { connection, window ->
            if (window.questions >= limits.questions || window.narrowing >= limits.narrowingRefusals) {
                done(Step(allowed = false))
            } else {
                val asked = window.copy(questions = window.questions + 1)
                write(connection, check, asked)
                    .chain { _ ->
                        connection.preparedQuery(ACCESS).execute(Tuple.of(Ids.newId(), check.consentId, check.tppId))
                    }
                    .map { Step(allowed = true, last = asked.questions == limits.questions) }
            }
        }
        if (step.last) report(questionsReached, "questions", check)
        return step.allowed
    }

    override suspend fun answer(check: FundsCheck, covered: Boolean): Boolean {
        val step = locked(check) { connection, window ->
            if (window.narrowing >= limits.narrowingRefusals) {
                // A "yes" is withheld too: answering only one of the two would tell them apart.
                done(Step(allowed = false))
            } else if (covered || (window.lowestRefused != null && check.amount >= window.lowestRefused)) {
                done(Step(allowed = true))
            } else {
                val refused = window.copy(narrowing = window.narrowing + 1, lowestRefused = check.amount)
                write(connection, check, refused)
                    .map { Step(allowed = true, last = refused.narrowing == limits.narrowingRefusals) }
            }
        }
        if (step.last) report(refusalsReached, "refusals", check)
        return step.allowed
    }

    /** Deletes the windows that are over, for all consents. */
    suspend fun purge(): Int = pool.query(PURGE).execute().awaitSuspending().rowCount()

    /** Runs [work] with the current window of this consent, one request at a time. */
    private suspend fun locked(check: FundsCheck, work: (SqlConnection, Window) -> Uni<Step>): Step =
        pool.withTransaction { connection ->
            // Two statements, so the window is read after the lock was granted.
            connection.preparedQuery(LOCK).execute(Tuple.of("funds|${check.consentId}"))
                .chain { _ -> connection.preparedQuery(WINDOW).execute(Tuple.of(check.consentId)) }
                .map { rows ->
                    rows.firstOrNull()?.let {
                        Window(
                            isNew = false,
                            questions = it.getInteger("questions"),
                            narrowing = it.getInteger("narrowing_refusals"),
                            lowestRefused = it.getBigDecimal("lowest_refused"),
                        )
                    } ?: Window()
                }
                .chain { window -> work(connection, window) }
        }.awaitSuspending()

    private fun write(connection: SqlConnection, check: FundsCheck, window: Window) =
        connection.preparedQuery(WRITE).execute(
            Tuple.of(check.consentId, window.questions, window.narrowing, window.lowestRefused, window.isNew),
        )

    private fun done(step: Step): Uni<Step> = Uni.createFrom().item(step)

    /** Counted once per consent and window, when the last permitted step is taken. */
    private fun report(counter: Counter, limit: String, check: FundsCheck) {
        counter.increment()
        LOG.warnf("Funds confirmation: the limit of %s is reached, consent %s", limit, check.consentId)
    }

    private fun reached(registry: MeterRegistry, limit: String): Counter =
        Counter.builder("openbank.psd2.funds.confirmation.limit.reached").tag("limit", limit).register(registry)

    private data class Window(
        val isNew: Boolean = true,
        val questions: Int = 0,
        val narrowing: Int = 0,
        val lowestRefused: BigDecimal? = null,
    )

    private data class Step(val allowed: Boolean, val last: Boolean = false)

    private companion object {
        val LOG: Logger = Logger.getLogger(PgFundsCheckLedger::class.java)

        const val LOCK = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($1, 0))"

        const val WINDOW = """
            SELECT questions, narrowing_refusals, lowest_refused FROM funds_check_window
            WHERE consent_id = $1 AND window_start > clock_timestamp() - INTERVAL '24 hours'
        """

        // $5: the window before is over or there was none, so this one starts now.
        const val WRITE = """
            INSERT INTO funds_check_window AS w
                (consent_id, window_start, questions, narrowing_refusals, lowest_refused)
            VALUES ($1, clock_timestamp(), $2, $3, $4)
            ON CONFLICT (consent_id) DO UPDATE SET
                window_start = CASE WHEN $5::boolean THEN EXCLUDED.window_start ELSE w.window_start END,
                questions = EXCLUDED.questions,
                narrowing_refusals = EXCLUDED.narrowing_refusals,
                lowest_refused = EXCLUDED.lowest_refused
        """

        const val ACCESS = """
            INSERT INTO ais_access (id, consent_id, tpp_id, resource, psu_present, accessed_at)
            VALUES ($1, $2, $3, 'funds', FALSE, clock_timestamp())
        """

        // now() and not clock_timestamp(): an index cannot be searched with a volatile expression.
        const val PURGE = "DELETE FROM funds_check_window WHERE window_start <= now() - INTERVAL '24 hours'"
    }
}

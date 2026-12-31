// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.persistence.repository

import com.openbank.swift.application.port.out.RedriveBackoff
import com.openbank.swift.application.port.out.RescheduleOutcome
import com.openbank.swift.application.port.out.SwiftDebtorStandingRetryPort
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.util.UUID

/**
 * Native SQL over the V15 retry columns. They are not mapped on `SwiftMessageEntity`, so a merge
 * of the aggregate can neither schedule a message nor clear its schedule.
 */
@ApplicationScoped
class SwiftDebtorStandingRetryRepository : SwiftDebtorStandingRetryPort {

    override suspend fun dueIds(now: Instant, limit: Int): List<UUID> = Panache.withSession {
        Panache.getSession().chain { session ->
            session.createNativeQuery<Any>(DUE_SQL)
                .setParameter("now", now)
                .setParameter("limit", limit.coerceAtLeast(1))
                .resultList
        }
    }.awaitSuspending().map { it as? UUID ?: UUID.fromString(it.toString()) }

    /**
     * The row lock makes a second sweep wait, then re-check the due condition against the new time and
     * find nothing.
     */
    override suspend fun claim(id: UUID, now: Instant, leaseUntil: Instant): Int? = Panache.withTransaction {
        Panache.getSession().chain { session ->
            session.createNativeQuery<Any>("$ATTEMPTS_SQL AND $DUE FOR UPDATE")
                .setParameter("id", id)
                .setParameter("now", now)
                .resultList
                .chain { rows ->
                    val counted = rows.firstOrNull() ?: return@chain Uni.createFrom().item(null as Int?)
                    val attempt = (counted as Number).toInt() + 1
                    session.createNativeMutationQuery(SCHEDULE_SQL)
                        .setParameter("id", id)
                        .setParameter("attempts", attempt)
                        .setParameter("nextAt", leaseUntil)
                        .executeUpdate()
                        .map<Int?> { attempt }
                }
        }
    }.awaitSuspending()

    override suspend fun defer(id: UUID, now: Instant, backoff: RedriveBackoff): RescheduleOutcome? =
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.createNativeQuery<Any>("$ATTEMPTS_SQL AND $UNSENT FOR UPDATE")
                    .setParameter("id", id)
                    .resultList
                    .chain { rows ->
                        val held = rows.firstOrNull()
                            ?: return@chain Uni.createFrom().item(null as RescheduleOutcome?)
                        val attempts = (held as Number).toInt()
                        if (attempts >= backoff.maxAttempts) {
                            val spent: RescheduleOutcome? = RescheduleOutcome(attempts, null, exhausted = true)
                            return@chain Uni.createFrom().item(spent)
                        }
                        val nextAt = now.plus(backoff.delayAfter(attempts + 1))
                        session.createNativeMutationQuery(SCHEDULE_SQL)
                            .setParameter("id", id)
                            .setParameter("attempts", attempts)
                            .setParameter("nextAt", nextAt)
                            .executeUpdate()
                            .map<RescheduleOutcome?> { RescheduleOutcome(attempts, nextAt, exhausted = false) }
                    }
            }
        }.awaitSuspending()

    override suspend fun reopen(id: UUID, now: Instant, backoff: RedriveBackoff) {
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.createNativeQuery<Any>("$ATTEMPTS_SQL AND $CLAIMED FOR UPDATE")
                    .setParameter("id", id)
                    .resultList
                    .chain { rows ->
                        val counted = rows.firstOrNull() ?: return@chain Uni.createFrom().item(0)
                        val attempts = (counted as Number).toInt()
                        val spent = attempts >= backoff.maxAttempts
                        session.createNativeMutationQuery(REOPEN_SQL)
                            .setParameter("id", id)
                            .setParameter("nextAt", if (spent) now else now.plus(backoff.delayAfter(attempts + 1)))
                            .executeUpdate()
                    }
            }
        }.awaitSuspending()
    }

    override suspend fun restart(id: UUID, now: Instant, nextAt: Instant) {
        Panache.withTransaction {
            Panache.getSession().chain { session ->
                session.createNativeMutationQuery(RESTART_SQL)
                    .setParameter("id", id)
                    .setParameter("now", now)
                    .setParameter("nextAt", nextAt)
                    .executeUpdate()
            }
        }.awaitSuspending()
    }

    private companion object {
        const val UNSENT = "message_type = 'MT103' AND status = 'VALIDATED' AND scheme_dispatched_at IS NULL"
        const val CLAIMED = "message_type = 'MT103' AND status = 'VALIDATED' AND scheme_dispatched_at IS NOT NULL"
        const val DUE = "$UNSENT AND debtor_standing_next_at IS NOT NULL AND debtor_standing_next_at <= :now"

        const val DUE_SQL = "SELECT id FROM swift_messages WHERE $DUE ORDER BY debtor_standing_next_at LIMIT :limit"

        const val ATTEMPTS_SQL = "SELECT debtor_standing_attempts FROM swift_messages WHERE id = :id"

        const val SCHEDULE_SQL = "UPDATE swift_messages SET debtor_standing_attempts = :attempts, " +
            "debtor_standing_next_at = :nextAt WHERE id = :id"

        const val REOPEN_SQL = "UPDATE swift_messages SET scheme_dispatched_at = NULL, " +
            "debtor_standing_next_at = :nextAt WHERE id = :id"

        const val RESTART_SQL = "UPDATE swift_messages SET scheme_dispatched_at = NULL, " +
            "debtor_standing_attempts = 0, release_window_started_at = :now, " +
            "debtor_standing_next_at = :nextAt WHERE id = :id AND $CLAIMED"
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.gdpr

import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/**
 * What one service does with one dataset. The SQL is a constant of the service; `?1` is the party id.
 * [delete] and [anonymise] change rows, [retain] and [pending] only count them.
 */
class ErasureStep private constructor(
    internal val dataset: String,
    internal val action: ErasureAction,
    internal val sql: String,
    internal val basis: String?,
) {
    internal val changesRows get() = action == ErasureAction.ERASED || action == ErasureAction.ANONYMISED

    companion object {
        fun delete(table: String, where: String) =
            ErasureStep(table, ErasureAction.ERASED, "DELETE FROM $table WHERE $where", null)

        fun anonymise(table: String, set: String, where: String) =
            ErasureStep(table, ErasureAction.ANONYMISED, "UPDATE $table SET $set WHERE $where", null)

        /** Kept because [basis], a decision that exists, says so. */
        fun retain(table: String, where: String, basis: String, dataset: String = table) =
            ErasureStep(dataset, ErasureAction.RETAINED, count(table, where), basis)

        /** Kept because no decision exists; [question] says which one is missing. */
        fun pending(table: String, where: String, question: String, dataset: String = table) =
            ErasureStep(dataset, ErasureAction.RETAINED_PENDING_DECISION, count(table, where), question)

        private fun count(table: String, where: String) = "SELECT count(*) FROM $table WHERE $where"
    }
}

/** Runs the steps in order. All of them commit or none does, and a repeated run finds nothing left to do. */
class PartyErasureSteps(private vararg val steps: ErasureStep) {
    suspend fun erase(partyId: UUID): List<ErasureItem> =
        Panache.withTransaction { Panache.getSession().flatMap { on(it, partyId) } }.awaitSuspending()

    /** Like [erase], and later writes for this party can be refused with [ErasedParties.unlessErased]. */
    suspend fun eraseAndRemember(partyId: UUID): List<ErasureItem> = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            ErasedParties.remember(session, partyId).chain { _ -> on(session, partyId) }
        }
    }.awaitSuspending()

    /** In the caller's transaction. One statement after another: a reactive session does not run two at a time. */
    fun on(session: Mutiny.Session, partyId: UUID): Uni<List<ErasureItem>> =
        steps.fold(Uni.createFrom().item(emptyList<ErasureItem>())) { done, step ->
            done.chain { items -> step.run(session, partyId).map { items + step.report(it) } }
        }.map { it.ifEmpty { listOf(ErasureItem("all", ErasureAction.NOTHING_HELD, 0)) } }

    private fun ErasureStep.run(session: Mutiny.Session, partyId: UUID): Uni<Long> = if (changesRows) {
        session.createNativeQuery<Any>(sql).setParameter(1, partyId).executeUpdate().map { it.toLong() }
    } else {
        session.createNativeQuery(sql, java.lang.Long::class.java).setParameter(1, partyId).singleResult
            .map { it.toLong() }
    }

    private fun ErasureStep.report(records: Long): List<ErasureItem> =
        if (records == 0L) emptyList() else listOf(ErasureItem(dataset, action, records, basis))
}

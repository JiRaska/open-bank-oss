// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.application

import com.openbank.libs.domain.error.NotFound
import com.openbank.libs.domain.error.requireValid
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.domain.EvaluationScope
import com.openbank.operationalresilience.domain.RegimeActivation
import com.openbank.operationalresilience.domain.RegimeEvaluator
import com.openbank.operationalresilience.domain.RegimeOutcome
import com.openbank.operationalresilience.domain.ScopeSnapshot
import java.time.Instant
import java.util.UUID

/** Adapter resolves the authenticated security identity itself and applies the scoped policy. */
interface RegimeEvaluationAuthorization {
    suspend fun requireEvaluate(scope: EvaluationScope): StaffIdentity

    suspend fun requireRead(scope: EvaluationScope)
}

/** Resolve approved facts and candidate regimes at exactly the retained snapshot. */
interface RegimeEvaluationSource {
    suspend fun findSnapshot(scope: EvaluationScope, snapshotId: String): ScopeSnapshot?

    suspend fun candidateRegimes(snapshot: ScopeSnapshot): Set<String>

    suspend fun activations(snapshot: ScopeSnapshot): List<RegimeActivation>
}

data class RecordedRegimeEvaluation(
    val id: UUID,
    val scope: EvaluationScope,
    val snapshotId: String,
    val asOf: Instant,
    val outcomes: List<RegimeOutcome>,
)

data class RegimeEvaluationPage(val items: List<RecordedRegimeEvaluation>, val nextCursor: UUID?)

/** Append atomically and return the retained result on an identical retry. */
interface RegimeEvaluationStore {
    suspend fun appendOrFind(evaluation: RecordedRegimeEvaluation, actor: StaffIdentity): RecordedRegimeEvaluation

    suspend fun find(scope: EvaluationScope, id: UUID): RecordedRegimeEvaluation?

    suspend fun findBySnapshot(scope: EvaluationScope, snapshotId: String): RecordedRegimeEvaluation?

    suspend fun list(scope: EvaluationScope, limit: Int, after: UUID?): RegimeEvaluationPage
}

class RegimeEvaluationService(
    private val authorization: RegimeEvaluationAuthorization,
    private val source: RegimeEvaluationSource,
    private val store: RegimeEvaluationStore,
    private val evaluator: RegimeEvaluator,
    private val newId: () -> UUID = { Ids.newId() },
) {
    suspend fun evaluate(scope: EvaluationScope, snapshotId: String): RecordedRegimeEvaluation {
        val actor = authorization.requireEvaluate(scope)
        val snapshot = source.findSnapshot(scope, snapshotId)
            ?.takeIf { it.scope == scope && it.id == snapshotId } ?: throw NotFound("Snapshot not found")
        store.findBySnapshot(scope, snapshotId)?.let {
            if (it.scope != scope || it.snapshotId != snapshotId) throw NotFound("Evaluation not found")
            return it
        }
        val outcomes = evaluator.evaluate(snapshot, source.candidateRegimes(snapshot), source.activations(snapshot))
        return store.appendOrFind(
            RecordedRegimeEvaluation(newId(), scope, snapshot.id, snapshot.asOf, outcomes),
            actor,
        )
    }

    suspend fun read(scope: EvaluationScope, id: UUID): RecordedRegimeEvaluation? {
        authorization.requireRead(scope)
        return store.find(scope, id)?.takeIf { it.scope == scope && it.id == id }
    }
    suspend fun list(scope: EvaluationScope, limit: Int, after: UUID?): RegimeEvaluationPage {
        authorization.requireRead(scope)
        requireValid(limit in 1..MAX_PAGE_SIZE, "limit") { "limit must be between 1 and $MAX_PAGE_SIZE" }
        val page = store.list(scope, limit, after)
        check(page.items.all { it.scope == scope }) { "evaluation page scope mismatch" }
        return page
    }

    companion object {
        const val MAX_PAGE_SIZE = 100
    }
}

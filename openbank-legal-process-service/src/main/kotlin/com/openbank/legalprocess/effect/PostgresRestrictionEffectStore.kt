// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.StaffPerson
import com.openbank.legalprocess.case.EFFECTIVE_CASE_RESTRICTED
import com.openbank.legalprocess.case.LegalCaseActor
import com.openbank.legalprocess.case.LegalInstrumentKind
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.LegalKind
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RevisionGuard
import com.openbank.libs.restriction.RevisionOutcome
import com.openbank.libs.restriction.TippingOffClass
import jakarta.enterprise.context.ApplicationScoped
import org.postgresql.util.PGobject
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

internal data class ProposeRestriction(
    val caseId: UUID,
    val instrumentId: UUID,
    /** Null proposes a new restriction; otherwise the next revision of an existing one. */
    val restrictionId: UUID?,
    val expectedRevision: Long,
    val scope: EffectScope?,
    val disposition: RestrictionDisposition,
    val extent: EffectExtent?,
)

/** A claimed outbox row, read and leased in its own short transaction (no connection across the send). */
internal data class OutboxDelivery(
    val id: Long,
    val restrictionId: UUID,
    val revision: Long,
    val target: OutboxTarget,
    val payload: String,
    val attempt: Int,
)

/**
 * Four-eyes restriction effects (ADR-0397 D2/D5). The maker proposes complete terms; a DIFFERENT
 * human confirms the same content digest; the confirming transaction writes both outbox rows. A
 * machine identity can never confirm: the domain refuses `service-account-*` and the table CHECKs.
 * "Different" means by username AND by token `sub` ([StaffPerson]). A proposal recorded without a
 * `sub` can never be confirmed; the next revision may be proposed over it instead.
 */
// Same shape as PostgresLegalCaseStore: SQL column indexes, one rollback for every failure, and the
// four-eyes refusals as distinct, explicit throws in one transaction.
@ApplicationScoped
@Suppress("TooManyFunctions", "MagicNumber", "ThrowsCount", "LongMethod", "TooGenericExceptionCaught")
internal class PostgresRestrictionEffectStore(private val dataSource: DataSource) {
    fun propose(actor: LegalCaseActor, command: ProposeRestriction): RestrictionEffectView {
        requireHuman(actor)
        return transaction { db ->
            val case = visibleCase(db, command.caseId, actor)
            val instrument = currentInstrument(db, command.caseId, command.instrumentId)
            val legalKind = instrument.kind.restrictionKind()
            val tippingOff = if (case.restricted) TippingOffClass.RESTRICTED else TippingOffClass.NONE
            val existing = command.restrictionId?.let { lockRestriction(db, it, command.caseId) }
            val terms = if (existing == null) {
                require(command.restrictionId == null && command.expectedRevision == 0L) {
                    "A new restriction starts at revision 0"
                }
                require(command.disposition == RestrictionDisposition.HOLD) { "A new restriction is a HOLD" }
                val scope = requireNotNull(command.scope) { "scope is required" }
                if (scope.type == EffectScopeType.PARTY) {
                    require(scope.id == instrument.subjectPartyId) { "A party scope must be the instrument's subject" }
                }
                RestrictionTerms(
                    Ids.newId(), 1, legalKind, scope, command.disposition, command.extent, tippingOff,
                    command.caseId, command.instrumentId, instrument.revision,
                )
            } else {
                if (existing.currentRevision !=
                    command.expectedRevision
                ) {
                    throw RestrictionEffectConflict("stale revision")
                }
                requireSettledRevision(db, existing, command.disposition)
                if (existing.released) throw RestrictionEffectConflict("a released restriction is final")
                require(command.scope == null || command.scope == existing.scope) { "Scope never changes" }
                require(existing.instrumentId == command.instrumentId) { "Instrument never changes" }
                RestrictionTerms(
                    existing.restrictionId, existing.currentRevision + 1, existing.legalKind, existing.scope,
                    command.disposition, command.extent, existing.tippingOff, command.caseId, command.instrumentId,
                    instrument.revision,
                )
            }
            if (existing == null) {
                db.update(
                    INSERT_RESTRICTION, terms.restrictionId, terms.caseId, terms.instrumentId, terms.legalKind.name,
                    terms.scope.type.name, terms.scope.id, terms.scope.currency?.code, terms.tippingOff.name,
                )
            } else {
                db.update(UPDATE_CURRENT, terms.revision, terms.restrictionId)
            }
            val limited = terms.extent as? EffectExtent.Limited
            db.update(
                INSERT_REVISION, terms.restrictionId, terms.revision, terms.instrumentRevision, terms.disposition.name,
                when (terms.extent) {
                    null -> null
                    EffectExtent.Full -> "FULL"
                    is EffectExtent.Limited -> "LIMITED"
                },
                limited?.value, limited?.currency?.code, terms.contentSha256, actor.subject,
                actor.personSub,
            )
            audit(db, terms.caseId, actor, "PROPOSE_RESTRICTION", terms.revision)
            view(db, terms.restrictionId)
        }
    }

    /**
     * The next revision waits for the confirmation of the current one, unless that proposal has no
     * proposer `sub`: it can never be confirmed, so it is proposed over. Never by a first release.
     */
    private fun requireSettledRevision(db: Connection, state: RestrictionRow, next: RestrictionDisposition) {
        if (state.confirmedRevision != state.currentRevision &&
            terms(db, state, state.currentRevision).second.identified
        ) {
            throw RestrictionEffectConflict("the previous revision is not confirmed yet")
        }
        require(state.confirmedRevision != null || next == RestrictionDisposition.HOLD) {
            "Only a confirmed restriction can be released"
        }
    }

    /**
     * The checker restates the revision and its digest. Refused when the confirmer is the proposer,
     * a machine, the digest differs, the instrument moved on since the proposal, or the shared
     * RevisionGuard would not APPLY it over the last confirmed revision.
     */
    fun confirm(
        actor: LegalCaseActor,
        caseId: UUID,
        restrictionId: UUID,
        revision: Long,
        contentSha256: String,
        watermark: Instant,
    ): RestrictionEffectView {
        requireHuman(actor)
        return transaction { db ->
            visibleCase(db, caseId, actor)
            val state = lockRestriction(db, restrictionId, caseId) ?: throw RestrictionEffectMissing()
            if (state.currentRevision != revision || state.confirmedRevision == revision) {
                throw RestrictionEffectConflict("nothing to confirm at this revision")
            }
            val proposed = terms(db, state, revision)
            if (proposed.first.contentSha256 != contentSha256) throw RestrictionEffectConflict("digest differs")
            val proposer = proposed.second
            if (!proposer.identified || proposer.matches(actor.person) || proposedBefore(db, state, actor)) {
                throw FourEyesViolation()
            }
            val instrument = currentInstrument(db, caseId, state.instrumentId)
            if (instrument.revision != proposed.first.instrumentRevision) {
                throw RestrictionEffectConflict("the instrument was revised after the proposal")
            }
            val previous = state.confirmedRevision?.let { terms(db, state, it).first.toRestriction() }
            val incoming = proposed.first.toRestriction()
            if (RevisionGuard.evaluate(previous, incoming) != RevisionOutcome.APPLY) {
                throw RestrictionEffectConflict("revision guard refused")
            }
            db.update(CONFIRM_REVISION, actor.subject, actor.personSub, restrictionId, revision)
            db.update(UPDATE_CONFIRMED, revision, restrictionId)
            db.update(
                INSERT_OUTBOX,
                restrictionId,
                revision,
                OutboxTarget.LEDGER.name,
                json(RestrictionWire.ledgerBody(incoming)),
            )
            db.update(
                INSERT_OUTBOX,
                restrictionId,
                revision,
                OutboxTarget.TOPIC.name,
                json(RestrictionWire.topicRecord(incoming, watermark)),
            )
            audit(db, caseId, actor, "CONFIRM_RESTRICTION", revision)
            view(db, restrictionId)
        }
    }

    fun list(actor: LegalCaseActor, caseId: UUID): List<RestrictionEffectView> = transaction { db ->
        visibleCase(db, caseId, actor)
        val ids = db.query(
            "SELECT restriction_id FROM legal_restriction WHERE case_id = ? ORDER BY created_at, restriction_id",
            caseId,
        ) {
            buildList { while (next()) add(getObject(1, UUID::class.java)) }
        }
        audit(db, caseId, actor, "READ_RESTRICTIONS", null)
        ids.map { view(db, it) }
    }

    /** Lease up to [limit] due rows of one target: attempt+1 and push next_attempt_at past the lease. */
    fun claim(target: OutboxTarget, limit: Int, leaseSeconds: Long): List<OutboxDelivery> = transaction { db ->
        db.query(CLAIM, leaseSeconds.toString(), target.name, limit) {
            buildList {
                while (next()) {
                    add(
                        OutboxDelivery(
                            getLong("id"),
                            getObject("restriction_id", UUID::class.java),
                            getLong("revision"),
                            target,
                            getString("payload"),
                            getInt("attempt_count"),
                        ),
                    )
                }
            }
        }
    }

    fun delivered(id: Long, outcome: String) = transaction { db -> db.update(DELIVERED, outcome, id) }

    fun retry(id: Long, failure: String, backoffSeconds: Long) =
        transaction { db -> db.update(RETRY, failure.take(MAX_FAILURE), backoffSeconds.toString(), id) }

    /** Terminal: the receiver refused the revision (e.g. CONFLICT). Kept for an operator; never retried. */
    fun failed(id: Long, failure: String) = transaction { db -> db.update(FAILED, failure.take(MAX_FAILURE), id) }

    /** Undelivered, non-failed rows per target and the age of the oldest, for the alerting gauges. */
    fun backlog(): Map<OutboxTarget, Pair<Long, Double>> = transaction { db ->
        db.query(BACKLOG) {
            buildMap { while (next()) put(OutboxTarget.valueOf(getString(1)), getLong(2) to getDouble(3)) }
        }
    }

    fun failedCount(): Long = transaction { db ->
        db.query("SELECT count(*) FROM legal_restriction_outbox WHERE failed_at IS NOT NULL") {
            next()
            getLong(1)
        }
    }

    private fun view(db: Connection, restrictionId: UUID): RestrictionEffectView {
        val revisions = db.query(REVISIONS, restrictionId) {
            buildList {
                while (next()) {
                    add(
                        RestrictionRevisionView(
                            getLong("revision"), RestrictionDisposition.valueOf(getString("disposition")),
                            getString("extent_type"), getBigDecimal("extent_value")?.stripTrailingZeros(),
                            getString("extent_currency"), getInt("instrument_revision"), getString("content_sha256"),
                            getString("proposed_by"), instant("proposed_at"), getString("confirmed_by"),
                            nullableInstant("confirmed_at"),
                        ),
                    )
                }
            }
        }
        val deliveries = db.query(DELIVERIES, restrictionId) {
            buildList {
                while (next()) {
                    add(
                        RestrictionDeliveryView(
                            getLong("revision"),
                            OutboxTarget.valueOf(getString("target")),
                            getInt("attempt_count"),
                            getObject("delivered_at") != null,
                            getString("outcome"),
                            getObject("failed_at") != null,
                        ),
                    )
                }
            }
        }
        return db.query(SELECT_RESTRICTION, restrictionId) {
            check(next())
            val confirmed = getLong("confirmed_revision").takeUnless { wasNull() }
            RestrictionEffectView(
                restrictionId, getObject("case_id", UUID::class.java), getObject("instrument_id", UUID::class.java),
                LegalKind.valueOf(getString("legal_kind")), EffectScopeType.valueOf(getString("scope_type")),
                getObject("scope_id", UUID::class.java), getString("scope_currency"),
                TippingOffClass.valueOf(getString("tipping_off")), getLong("current_revision"), confirmed,
                effectPending = confirmed == null || deliveries.any { it.revision == confirmed && !it.delivered },
                revisions = revisions,
                deliveries = deliveries,
            )
        }
    }

    private data class CaseRow(val restricted: Boolean)

    private data class InstrumentRow(val kind: LegalInstrumentKind, val revision: Int, val subjectPartyId: UUID)

    private data class RestrictionRow(
        val restrictionId: UUID,
        val instrumentId: UUID,
        val legalKind: LegalKind,
        val scope: EffectScope,
        val tippingOff: TippingOffClass,
        val currentRevision: Long,
        val confirmedRevision: Long?,
        val released: Boolean,
    )

    /** Restricted cases behave as absent without clearance, exactly like the case endpoints. */
    private fun visibleCase(db: Connection, caseId: UUID, actor: LegalCaseActor): CaseRow = db.query(
        """
        SELECT $EFFECTIVE_CASE_RESTRICTED FROM legal_case c
        WHERE c.case_id = ?
          AND CASE WHEN ?::uuid IS NULL THEN (? OR NOT $EFFECTIVE_CASE_RESTRICTED) ELSE c.case_id = ? END
        FOR SHARE
        """,
        caseId,
        actor.restrictedCaseId,
        actor.restrictedClearance,
        actor.restrictedCaseId,
    ) {
        if (!next()) throw RestrictionEffectMissing()
        CaseRow(getBoolean(1))
    }

    private fun currentInstrument(db: Connection, caseId: UUID, instrumentId: UUID): InstrumentRow = db.query(
        """
        SELECT r.kind, r.revision, r.subject_party_id FROM legal_instrument i
        JOIN legal_instrument_revision r ON r.case_id = i.case_id AND r.instrument_id = i.instrument_id
            AND r.revision = i.current_revision
        WHERE i.case_id = ? AND i.instrument_id = ?
        """,
        caseId,
        instrumentId,
    ) {
        if (!next()) throw RestrictionEffectMissing()
        InstrumentRow(LegalInstrumentKind.valueOf(getString(1)), getInt(2), getObject(3, UUID::class.java))
    }

    private fun lockRestriction(db: Connection, restrictionId: UUID, caseId: UUID): RestrictionRow? = db.query(
        """
        SELECT r.*, EXISTS (
            SELECT 1 FROM legal_restriction_revision v WHERE v.restriction_id = r.restriction_id
                AND v.disposition = 'RELEASE' AND v.confirmed_by IS NOT NULL
        ) AS released
        FROM legal_restriction r WHERE r.restriction_id = ? AND r.case_id = ? FOR UPDATE
        """,
        restrictionId,
        caseId,
    ) {
        if (!next()) return@query null
        RestrictionRow(
            restrictionId,
            getObject("instrument_id", UUID::class.java),
            LegalKind.valueOf(getString("legal_kind")),
            EffectScope(
                EffectScopeType.valueOf(getString("scope_type")),
                getObject("scope_id", UUID::class.java),
                getString("scope_currency")?.let(CurrencyCode::of),
            ),
            TippingOffClass.valueOf(getString("tipping_off")),
            getLong("current_revision"),
            getLong("confirmed_revision").takeUnless { wasNull() },
            getBoolean("released"),
        )
    }

    /** Rebuild the stored terms of one revision; returns them with their proposer. */
    private fun terms(db: Connection, state: RestrictionRow, revision: Long): Pair<RestrictionTerms, StaffPerson> =
        db.query(
            "SELECT * FROM legal_restriction_revision v JOIN legal_restriction r USING (restriction_id) " +
                "WHERE v.restriction_id = ? AND v.revision = ?",
            state.restrictionId,
            revision,
        ) {
            check(next())
            val extent = when (getString("extent_type")) {
                null -> null

                "FULL" -> EffectExtent.Full

                else -> EffectExtent.Limited(
                    getBigDecimal("extent_value"),
                    CurrencyCode.of(getString("extent_currency")),
                )
            }
            RestrictionTerms(
                state.restrictionId, revision, state.legalKind, state.scope,
                RestrictionDisposition.valueOf(getString("disposition")), extent, state.tippingOff,
                getObject("case_id", UUID::class.java), state.instrumentId, getInt("instrument_revision"),
            ) to StaffPerson(getString("proposed_by"), getString("proposed_by_sub"))
        }

    /** Whether [actor] proposed, by username, an unconfirmed revision that the current one replaced. */
    private fun proposedBefore(db: Connection, state: RestrictionRow, actor: LegalCaseActor): Boolean = db.query(
        "SELECT 1 FROM legal_restriction_revision " +
            "WHERE restriction_id = ? AND revision > ? AND revision < ? AND proposed_by = ?",
        state.restrictionId,
        state.confirmedRevision ?: 0L,
        state.currentRevision,
        actor.subject,
    ) { next() }

    private fun audit(db: Connection, caseId: UUID, actor: LegalCaseActor, action: String, revision: Long?) = db.update(
        "INSERT INTO legal_case_audit (case_id, actor_subject, action, object_revision) VALUES (?, ?, ?, ?)",
        caseId,
        actor.subject,
        action,
        revision?.toInt(),
    )

    private fun requireHuman(actor: LegalCaseActor) {
        require(actor.subject.isNotBlank() && actor.subject.length <= MAX_ACTOR) { "Invalid actor" }
        if (actor.subject.startsWith(SERVICE_ACCOUNT_PREFIX) || !actor.person.identified) throw FourEyesViolation()
    }

    private fun json(value: Map<String, Any?>): PGobject = PGobject().apply {
        type = "jsonb"
        this.value = MAPPER.writeValueAsString(value)
    }

    private fun <T> transaction(run: (Connection) -> T): T = dataSource.connection.use { db ->
        db.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        db.autoCommit = false
        try {
            run(db).also { db.commit() }
        } catch (failure: SQLException) {
            db.rollback()
            if (failure.sqlState == UNIQUE_VIOLATION || failure.sqlState == CHECK_VIOLATION) {
                throw RestrictionEffectConflict("constraint")
            }
            throw failure
        } catch (failure: Exception) {
            db.rollback()
            throw failure
        }
    }

    private companion object {
        val MAPPER = jacksonObjectMapper()
        const val MAX_ACTOR = 255
        const val MAX_FAILURE = 64
        const val SERVICE_ACCOUNT_PREFIX = "service-account-"
        const val UNIQUE_VIOLATION = "23505"
        const val CHECK_VIOLATION = "23514"
        const val INSERT_RESTRICTION = """
            INSERT INTO legal_restriction (restriction_id, case_id, instrument_id, legal_kind, scope_type, scope_id,
                scope_currency, tipping_off, current_revision) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)
        """
        const val UPDATE_CURRENT = "UPDATE legal_restriction SET current_revision = ? WHERE restriction_id = ?"
        const val UPDATE_CONFIRMED = "UPDATE legal_restriction SET confirmed_revision = ? WHERE restriction_id = ?"
        const val INSERT_REVISION = """
            INSERT INTO legal_restriction_revision (restriction_id, revision, instrument_revision, disposition,
                extent_type, extent_value, extent_currency, content_sha256, proposed_by, proposed_by_sub)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """
        const val CONFIRM_REVISION = """
            UPDATE legal_restriction_revision SET confirmed_by = ?, confirmed_by_sub = ?,
                confirmed_at = clock_timestamp()
            WHERE restriction_id = ? AND revision = ? AND confirmed_by IS NULL
        """
        const val INSERT_OUTBOX =
            "INSERT INTO legal_restriction_outbox (restriction_id, revision, target, payload) VALUES (?, ?, ?, ?)"
        const val CLAIM = """
            UPDATE legal_restriction_outbox o SET attempt_count = o.attempt_count + 1,
                next_attempt_at = clock_timestamp() + (?::text || ' seconds')::interval
            WHERE o.id IN (
                SELECT id FROM legal_restriction_outbox
                WHERE target = ? AND delivered_at IS NULL AND failed_at IS NULL AND next_attempt_at <= clock_timestamp()
                ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED
            )
            RETURNING o.id, o.restriction_id, o.revision, o.payload::text AS payload, o.attempt_count
        """
        const val DELIVERED =
            "UPDATE legal_restriction_outbox SET delivered_at = clock_timestamp(), outcome = ?, last_failure = NULL WHERE id = ?"
        const val RETRY = """
            UPDATE legal_restriction_outbox SET last_failure = ?,
                next_attempt_at = clock_timestamp() + (?::text || ' seconds')::interval WHERE id = ?
        """
        const val FAILED =
            "UPDATE legal_restriction_outbox SET failed_at = clock_timestamp(), last_failure = ? WHERE id = ?"
        const val BACKLOG = """
            SELECT target, count(*), coalesce(extract(epoch FROM clock_timestamp() - min(created_at)), 0)
            FROM legal_restriction_outbox WHERE delivered_at IS NULL AND failed_at IS NULL GROUP BY target
        """
        const val SELECT_RESTRICTION = "SELECT * FROM legal_restriction WHERE restriction_id = ?"
        const val REVISIONS = "SELECT * FROM legal_restriction_revision WHERE restriction_id = ? ORDER BY revision"
        const val DELIVERIES = """
            SELECT revision, target, attempt_count, delivered_at, outcome, failed_at FROM legal_restriction_outbox
            WHERE restriction_id = ? ORDER BY revision, target
        """
    }
}

internal class RestrictionEffectMissing : RuntimeException()

private fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

private fun ResultSet.nullableInstant(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()

private fun PreparedStatement.bind(parameters: Array<out Any?>) {
    parameters.forEachIndexed { index, value ->
        when (value) {
            is Instant -> setObject(index + 1, value.atOffset(ZoneOffset.UTC))
            is BigDecimal -> setBigDecimal(index + 1, value)
            else -> setObject(index + 1, value)
        }
    }
}

private fun Connection.update(sql: String, vararg parameters: Any?) {
    prepareStatement(sql).use { statement ->
        statement.bind(parameters)
        check(statement.executeUpdate() == 1)
    }
}

private fun <T> Connection.query(sql: String, vararg parameters: Any?, read: ResultSet.() -> T): T =
    prepareStatement(sql).use { statement ->
        statement.bind(parameters)
        statement.executeQuery().use { rows -> rows.read() }
    }

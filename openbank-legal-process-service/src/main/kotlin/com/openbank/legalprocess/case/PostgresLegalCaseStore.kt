// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.case

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.legalprocess.worm.EvidenceDigestMismatch
import com.openbank.legalprocess.worm.EvidenceObjectStore
import com.openbank.libs.domain.identifiers.Ids
import jakarta.enterprise.context.ApplicationScoped
import org.postgresql.util.PGobject
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

private data class CaseState(
    val caseId: UUID,
    val reference: String,
    val restricted: Boolean,
    val effectivelyRestricted: Boolean,
    val revision: Int,
    val assignee: String?,
    val createdAt: Instant,
)

private data class InstrumentState(val revision: Int, val restricted: Boolean)

private val MAPPER = jacksonObjectMapper()
private val MAP_TYPE = object : TypeReference<Map<String, String>>() {}

@ApplicationScoped
@Suppress("TooManyFunctions", "MagicNumber")
internal class PostgresLegalCaseStore(private val dataSource: DataSource, private val evidence: EvidenceObjectStore) :
    LegalCaseStore {
    override fun create(actor: LegalCaseActor, command: CreateLegalCase): LegalCaseView {
        validateActor(actor)
        require(command.reference.isNotBlank() && command.reference.length <= MAX_REFERENCE) {
            "Invalid case reference"
        }
        val requested = command.instrument
        val receiptId = caseEvidenceReceiptId(requested.evidenceReference)
        if (receiptId == null) validateEvidence(requested.validated())
        val caseId = Ids.newId()
        val instrumentId = Ids.newId()
        return transaction { db ->
            val snapshot = receiptId?.let {
                db.resolveCaseReceiptEvidence(it, actor, command.restricted, requested)
            } ?: requested
            db.update(INSERT_CASE, caseId, command.reference, command.restricted)
            db.update(
                INSERT_CASE_REVISION,
                caseId,
                command.reference,
                command.restricted,
                creationDigest(caseId, command.reference, command.restricted),
                actor.subject,
            )
            db.update(INSERT_INSTRUMENT, caseId, instrumentId)
            insertInstrumentRevision(db, caseId, instrumentId, 1, snapshot, actor.subject)
            audit(db, caseId, actor, LegalCaseAuditAction.CREATE, 1)
            view(db, findCase(db, caseId, actor.copy(restrictedClearance = true)))
        }
    }

    override fun list(actor: LegalCaseActor, offset: Int): LegalCasePage {
        validateActor(actor)
        require(offset >= 0) { "Negative offset" }
        return transaction { db ->
            val rows = db.query(
                "$CASE_SELECT WHERE (CASE WHEN ?::uuid IS NOT NULL THEN c.case_id = ? " +
                    "ELSE ? OR NOT $EFFECTIVE_CASE_RESTRICTED END) " +
                    "ORDER BY created_at DESC, case_id DESC LIMIT 51 OFFSET ?",
                actor.restrictedCaseId,
                actor.restrictedCaseId,
                actor.restrictedClearance,
                offset,
            ) { buildList { while (next()) add(caseState()) } }
            audit(db, null, actor, LegalCaseAuditAction.LIST, null, minOf(rows.size, PAGE_SIZE))
            LegalCasePage(rows.take(PAGE_SIZE).map { legalCaseView(it, emptyList()) }, rows.size > PAGE_SIZE)
        }
    }

    override fun detail(caseId: UUID, actor: LegalCaseActor): LegalCaseView {
        validateActor(actor)
        return transaction { db ->
            val state = findCase(db, caseId, actor, lock = true)
            val result = view(db, state)
            audit(db, caseId, actor, LegalCaseAuditAction.READ_DETAIL, state.revision)
            result
        }
    }

    override fun assign(caseId: UUID, actor: LegalCaseActor, expectedRevision: Int, assignee: String): LegalCaseView {
        validateActor(actor)
        require(expectedRevision >= 0 && assignee.isNotBlank() && assignee.length <= MAX_ACTOR) { "Invalid assignment" }
        return transaction { db ->
            val state = findCase(db, caseId, actor, lock = true)
            val replay = state.revision == expectedRevision + 1 &&
                latestCaseDigest(db, caseId, state.revision) == assignmentDigest(caseId, state.revision, assignee)
            if (state.revision != expectedRevision && !replay) throw LegalCaseConflict()
            if (!replay) {
                val revision = expectedRevision + 1
                db.update(
                    INSERT_ASSIGNMENT_REVISION,
                    caseId,
                    revision,
                    state.reference,
                    state.restricted,
                    assignee,
                    assignmentDigest(caseId, revision, assignee),
                    actor.subject,
                )
                db.update(UPDATE_CASE_ASSIGNMENT, assignee, revision, caseId)
            }
            audit(db, caseId, actor, LegalCaseAuditAction.ASSIGN, state.revision)
            view(db, findCase(db, caseId, actor))
        }
    }

    override fun reviseInstrument(
        caseId: UUID,
        instrumentId: UUID,
        actor: LegalCaseActor,
        expectedRevision: Int,
        snapshot: LegalInstrumentSnapshot,
    ): LegalInstrumentRevisionView {
        validateActor(actor)
        require(expectedRevision >= 0) { "Invalid expected revision" }
        val receiptId = caseEvidenceReceiptId(snapshot.evidenceReference)
        if (receiptId == null) validateEvidence(snapshot.validated())
        return transaction { db ->
            val state = findInstrument(db, caseId, instrumentId, actor)
            val valid = receiptId?.let {
                db.resolveCaseReceiptEvidence(it, actor, state.restricted, snapshot)
            } ?: snapshot
            val replay = state.revision == expectedRevision + 1 &&
                latestInstrumentDigest(db, caseId, instrumentId, state.revision) == valid.digest()
            if (state.revision != expectedRevision && !replay) throw LegalCaseConflict()
            val revision = if (replay) state.revision else expectedRevision + 1
            if (!replay) {
                insertInstrumentRevision(db, caseId, instrumentId, revision, valid, actor.subject)
                db.update(UPDATE_INSTRUMENT_REVISION, revision, caseId, instrumentId)
            }
            audit(db, caseId, actor, LegalCaseAuditAction.REVISE_INSTRUMENT, revision)
            instrumentRevision(db, caseId, instrumentId, revision)
        }
    }

    override fun timeline(caseId: UUID, actor: LegalCaseActor): LegalCaseTimeline {
        validateActor(actor)
        return transaction { db ->
            val state = findCase(db, caseId, actor, lock = true)
            val case = view(db, state)
            val caseRevisions = db.query(CASE_REVISIONS, caseId) {
                buildList {
                    while (next()) {
                        add(
                            LegalCaseRevisionView(
                                caseId = getObject("case_id", UUID::class.java),
                                revision = getInt("revision"),
                                reference = getString("reference"),
                                restricted = getBoolean("restricted"),
                                assignee = getString("assignee"),
                                digest = getString("digest"),
                                actorSubject = getString("actor_subject"),
                                recordedAt = instant("recorded_at"),
                            ),
                        )
                    }
                }
            }
            val instruments = db.query(
                "$INSTRUMENT_SELECT WHERE r.case_id = ? ORDER BY r.instrument_id, r.revision",
                caseId,
            ) {
                buildList { while (next()) add(instrumentRevision()) }
            }
            audit(db, caseId, actor, LegalCaseAuditAction.READ_TIMELINE, state.revision)
            LegalCaseTimeline(case, caseRevisions, instruments, auditRows(db, caseId))
        }
    }

    private fun findCase(db: Connection, caseId: UUID, actor: LegalCaseActor, lock: Boolean = false): CaseState {
        if (actor.restrictedCaseId != null && caseId != actor.restrictedCaseId) throw LegalCaseMissing()
        val suffix = if (lock) " FOR UPDATE" else ""
        return db.query(
            "$CASE_SELECT WHERE case_id = ? AND (? OR NOT $EFFECTIVE_CASE_RESTRICTED)$suffix",
            caseId,
            actor.restrictedClearance || actor.restrictedCaseId == caseId,
        ) {
            if (!next()) throw LegalCaseMissing()
            caseState()
        }
    }

    private fun findInstrument(
        db: Connection,
        caseId: UUID,
        instrumentId: UUID,
        actor: LegalCaseActor,
    ): InstrumentState = db.query(LOCK_INSTRUMENT, caseId, instrumentId, actor.restrictedClearance) {
        if (!next()) throw LegalCaseMissing()
        InstrumentState(getInt("current_revision"), getBoolean("effectively_restricted"))
    }

    private fun view(db: Connection, state: CaseState): LegalCaseView {
        val instruments = db.query(
            "$INSTRUMENT_SELECT JOIN legal_instrument i ON i.case_id = r.case_id " +
                "AND i.instrument_id = r.instrument_id AND i.current_revision = r.revision " +
                "WHERE r.case_id = ? ORDER BY r.instrument_id",
            state.caseId,
        ) { buildList { while (next()) add(instrumentRevision()) } }
        return legalCaseView(state, instruments)
    }

    private fun insertInstrumentRevision(
        db: Connection,
        caseId: UUID,
        instrumentId: UUID,
        revision: Int,
        snapshot: LegalInstrumentSnapshot,
        actor: String,
    ) {
        db.update(
            INSERT_INSTRUMENT_REVISION,
            caseId,
            instrumentId,
            revision,
            snapshot.kind.name,
            snapshot.jurisdiction,
            snapshot.subjectPartyId,
            snapshot.issuedAt,
            snapshot.servedAt,
            snapshot.publishedAt,
            snapshot.triggerAt,
            snapshot.knownAt,
            snapshot.authorityReference,
            snapshot.evidenceReference,
            snapshot.evidenceDigest,
            snapshot.packRevision,
            PGobject().apply {
                type = "jsonb"
                value = MAPPER.writeValueAsString(snapshot.reviewData)
            },
            snapshot.digest(),
            actor,
        )
    }

    private fun instrumentRevision(db: Connection, caseId: UUID, instrumentId: UUID, revision: Int) = db.query(
        "$INSTRUMENT_SELECT WHERE r.case_id = ? AND r.instrument_id = ? AND r.revision = ?",
        caseId,
        instrumentId,
        revision,
    ) {
        check(next())
        instrumentRevision()
    }

    private fun latestCaseDigest(db: Connection, caseId: UUID, revision: Int): String? =
        db.query("SELECT digest FROM legal_case_revision WHERE case_id = ? AND revision = ?", caseId, revision) {
            if (next()) getString(1) else null
        }

    private fun latestInstrumentDigest(db: Connection, caseId: UUID, instrumentId: UUID, revision: Int): String? =
        db.query(
            "SELECT snapshot_digest FROM legal_instrument_revision " +
                "WHERE case_id = ? AND instrument_id = ? AND revision = ?",
            caseId,
            instrumentId,
            revision,
        ) { if (next()) getString(1) else null }

    private fun audit(
        db: Connection,
        caseId: UUID?,
        actor: LegalCaseActor,
        action: LegalCaseAuditAction,
        revision: Int?,
        resultCount: Int = 1,
    ) {
        db.update(INSERT_AUDIT, caseId, actor.subject, action.name, revision, resultCount)
    }

    private fun auditRows(db: Connection, caseId: UUID): List<LegalCaseAuditView> = db.query(AUDIT_ROWS, caseId) {
        buildList {
            while (next()) {
                add(
                    LegalCaseAuditView(
                        id = getLong("id"),
                        caseId = getObject("case_id", UUID::class.java),
                        actorSubject = getString("actor_subject"),
                        action = LegalCaseAuditAction.valueOf(getString("action")),
                        objectRevision = getObject("object_revision", Int::class.javaObjectType),
                        resultCount = getInt("result_count"),
                        recordedAt = instant("recorded_at"),
                    ),
                )
            }
        }
    }

    private fun validateEvidence(snapshot: LegalInstrumentSnapshot) {
        val bytes = try {
            evidence.get(snapshot.evidenceReference, snapshot.evidenceDigest)
        } catch (mismatch: EvidenceDigestMismatch) {
            throw IllegalArgumentException("Evidence digest does not match the stored object", mismatch)
        }
        requireNotNull(bytes) { "Evidence object is absent" }
    }

    private fun validateActor(actor: LegalCaseActor) {
        require(actor.subject.isNotBlank() && actor.subject.length <= MAX_ACTOR) { "Invalid actor" }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun <T> transaction(run: (Connection) -> T): T = dataSource.connection.use { db ->
        db.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        db.autoCommit = false
        try {
            val result = run(db)
            db.commit()
            result
        } catch (failure: SQLException) {
            rollback(db, failure)
            if (failure.sqlState == UNIQUE_VIOLATION) throw LegalCaseConflict()
            throw failure
        } catch (failure: Exception) {
            rollback(db, failure)
            throw failure
        }
    }

    private fun rollback(db: Connection, failure: Exception) {
        try {
            db.rollback()
        } catch (rollbackFailure: SQLException) {
            failure.addSuppressed(rollbackFailure)
        }
    }

    private companion object {
        const val PAGE_SIZE = 50
        const val MAX_REFERENCE = 200
        const val MAX_ACTOR = 255
        const val UNIQUE_VIOLATION = "23505"
        const val CASE_SELECT = """
            SELECT c.case_id, c.reference, c.restricted, c.current_revision, c.assignee, c.created_at,
                   $EFFECTIVE_CASE_RESTRICTED AS effectively_restricted FROM legal_case c
        """
        const val INSTRUMENT_SELECT = """
            SELECT r.case_id, r.instrument_id, r.revision, r.kind, r.jurisdiction, r.subject_party_id,
                   r.issued_at, r.served_at, r.published_at, r.trigger_at, r.known_at,
                   r.authority_reference, r.evidence_reference, r.evidence_digest, r.pack_revision,
                   r.review_data, r.snapshot_digest, r.actor_subject, r.recorded_at
            FROM legal_instrument_revision r
        """
        const val INSERT_CASE =
            "INSERT INTO legal_case (case_id, reference, restricted, current_revision) VALUES (?, ?, ?, 1)"
        const val INSERT_CASE_REVISION = """
            INSERT INTO legal_case_revision (case_id, revision, reference, restricted, digest, actor_subject)
            VALUES (?, 1, ?, ?, ?, ?)
        """
        const val INSERT_ASSIGNMENT_REVISION = """
            INSERT INTO legal_case_revision (
                case_id, revision, reference, restricted, assignee, digest, actor_subject
            ) VALUES (?, ?, ?, ?, ?, ?, ?)
        """
        const val UPDATE_CASE_ASSIGNMENT =
            "UPDATE legal_case SET assignee = ?, current_revision = ? WHERE case_id = ?"
        const val INSERT_INSTRUMENT =
            "INSERT INTO legal_instrument (case_id, instrument_id, current_revision) VALUES (?, ?, 1)"
        const val INSERT_INSTRUMENT_REVISION = """
            INSERT INTO legal_instrument_revision (
                case_id, instrument_id, revision, kind, jurisdiction, subject_party_id,
                issued_at, served_at, published_at, trigger_at, known_at, authority_reference,
                evidence_reference, evidence_digest, pack_revision, review_data, snapshot_digest, actor_subject
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """
        const val UPDATE_INSTRUMENT_REVISION =
            "UPDATE legal_instrument SET current_revision = ? WHERE case_id = ? AND instrument_id = ?"
        const val LOCK_INSTRUMENT = """
            SELECT i.current_revision, $EFFECTIVE_CASE_RESTRICTED AS effectively_restricted
            FROM legal_instrument i JOIN legal_case c USING (case_id)
            WHERE i.case_id = ? AND i.instrument_id = ? AND (? OR NOT $EFFECTIVE_CASE_RESTRICTED)
            FOR UPDATE OF i, c
        """
        const val INSERT_AUDIT = """
            INSERT INTO legal_case_audit (case_id, actor_subject, action, object_revision, result_count)
            VALUES (?, ?, ?, ?, ?)
        """
        const val CASE_REVISIONS = """
            SELECT case_id, revision, reference, restricted, assignee, digest, actor_subject, recorded_at
            FROM legal_case_revision WHERE case_id = ? ORDER BY revision
        """
        const val AUDIT_ROWS = """
            SELECT id, case_id, actor_subject, action, object_revision, result_count, recorded_at
            FROM legal_case_audit WHERE case_id = ? ORDER BY id
        """
    }
}

private fun legalCaseView(state: CaseState, instruments: List<LegalInstrumentRevisionView>) = LegalCaseView(
    caseId = state.caseId,
    reference = state.reference,
    restricted = state.effectivelyRestricted,
    revision = state.revision,
    assignee = state.assignee,
    createdAt = state.createdAt,
    instruments = instruments,
)

private fun ResultSet.caseState() = CaseState(
    caseId = getObject("case_id", UUID::class.java),
    reference = getString("reference"),
    restricted = getBoolean("restricted"),
    effectivelyRestricted = getBoolean("effectively_restricted"),
    revision = getInt("current_revision"),
    assignee = getString("assignee"),
    createdAt = instant("created_at"),
)

private fun ResultSet.instrumentRevision(): LegalInstrumentRevisionView {
    val caseId = getObject("case_id", UUID::class.java)
    val instrumentId = getObject("instrument_id", UUID::class.java)
    val revision = getInt("revision")
    val snapshot = LegalInstrumentSnapshot(
        kind = LegalInstrumentKind.valueOf(getString("kind")),
        jurisdiction = getString("jurisdiction"),
        subjectPartyId = getObject("subject_party_id", UUID::class.java),
        issuedAt = instant("issued_at"),
        servedAt = nullableInstant("served_at"),
        publishedAt = nullableInstant("published_at"),
        triggerAt = instant("trigger_at"),
        knownAt = instant("known_at"),
        authorityReference = getString("authority_reference"),
        evidenceReference = getString("evidence_reference"),
        evidenceDigest = getString("evidence_digest"),
        packRevision = getString("pack_revision"),
        reviewData = MAPPER.readValue(getString("review_data"), MAP_TYPE),
    )
    return LegalInstrumentRevisionView(
        caseId = caseId,
        instrumentId = instrumentId,
        revision = revision,
        snapshot = snapshot,
        digest = getString("snapshot_digest"),
        verification = LegalVerificationReview(
            status = VerificationStatus.REVIEW_REQUIRED,
            caseId = caseId,
            instrumentId = instrumentId,
            revision = revision,
            subjectPartyId = snapshot.subjectPartyId,
            evidenceDigest = snapshot.evidenceDigest,
            packRevision = snapshot.packRevision,
        ),
        actorSubject = getString("actor_subject"),
        recordedAt = instant("recorded_at"),
    )
}

private fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()
private fun ResultSet.nullableInstant(column: String): Instant? =
    getObject(column, OffsetDateTime::class.java)?.toInstant()

private fun PreparedStatement.bind(parameters: Array<out Any?>) {
    parameters.forEachIndexed { index, value ->
        when (value) {
            is Instant -> setObject(index + 1, OffsetDateTime.ofInstant(value, ZoneOffset.UTC))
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

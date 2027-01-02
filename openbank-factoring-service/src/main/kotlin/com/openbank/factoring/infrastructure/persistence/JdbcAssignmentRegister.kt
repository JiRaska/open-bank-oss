// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.AssignmentRegister
import com.openbank.factoring.domain.model.AssignmentCase
import com.openbank.factoring.domain.model.AssignmentDecision
import com.openbank.factoring.domain.model.AssignmentEvidence
import com.openbank.libs.governance.Proposal
import com.openbank.libs.governance.ProposalState
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

/** Product rights are local decisions. Delegation has no write channel to the bank review table. */
internal class JdbcAssignmentRegister(private val source: DataSource) : AssignmentRegister {
    override fun pending(id: UUID): AssignmentDecision? = read(PENDING, id)

    override fun executed(ceremony: UUID): AssignmentDecision? = read(RETAINED, ceremony)

    private fun read(sql: String, key: UUID): AssignmentDecision? = source.connection.use { db ->
        db.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, key)
            stmt.executeQuery().use { it.singleDecision() }
        }
    }

    override fun insertIfCurrent(draft: AssignmentDecision): Boolean {
        val proposal = draft.review
        require(proposal.state == ProposalState.PROPOSED)
        val evidence = proposal.action
        val scope = evidence.scope
        // A rounded deadline would no longer match the exact authority snapshot on the next read.
        if (scope.expiresAt != scope.expiresAt.truncatedTo(ChronoUnit.MICROS) ||
            evidence.validUntil != evidence.validUntil.truncatedTo(ChronoUnit.MICROS)
        ) {
            return false
        }
        return source.connection.use { db ->
            val roster = db.createArrayOf("uuid", evidence.signers.toTypedArray())
            try {
                db.prepareStatement(INSERT).use { stmt ->
                    stmt.bind(
                        UUID.fromString(proposal.id), scope.business, scope.facility.toString(), scope.request,
                        scope.offer, scope.ceremony, scope.document, scope.authorityRevision, scope.partyEvidence,
                        scope.evidenceVersion, scope.originalSha256, scope.agreementBinding, scope.expiresAt,
                        evidence.delegationRevision, roster, evidence.validUntil, proposal.proposedBy,
                        UUID.fromString(proposal.proposerPersonId), proposal.proposedAt, proposal.expiresAt,
                    )
                    stmt.executeUpdate() == 1
                }
            } finally {
                roster.free()
            }
        }
    }

    override fun finishOnce(prior: AssignmentDecision, result: AssignmentDecision): Boolean {
        val old = prior.review
        val vote = result.review
        require(old.id == vote.id && old.state == ProposalState.PROPOSED)
        require(vote.state == ProposalState.EXECUTED || vote.state == ProposalState.REJECTED)
        require(old.action.sameAs(vote.action) && old.proposedBy == vote.proposedBy)
        return source.connection.use { db ->
            db.prepareStatement(VOTE).use { stmt ->
                stmt.bind(
                    vote.state.name,
                    vote.decidedBy,
                    UUID.fromString(vote.decidedByPersonId),
                    vote.decidedAt,
                    vote.decisionReason,
                    UUID.fromString(old.id),
                    old.action.scope.ceremony,
                    old.action.scope.authorityRevision,
                    old.action.scope.agreementBinding,
                    old.action.delegationRevision,
                    UUID.fromString(old.proposerPersonId),
                )
                stmt.executeUpdate() == 1
            }
        }
    }

    private fun PreparedStatement.bind(vararg values: Any?) {
        values.forEachIndexed { index, value ->
            when (value) {
                is Instant -> setTimestamp(index + 1, java.sql.Timestamp.from(value))
                is java.sql.Array -> setArray(index + 1, value)
                else -> setObject(index + 1, value)
            }
        }
    }

    private companion object {
        const val PENDING = "SELECT * FROM factoring_assignment_reviews" +
            " WHERE id=? AND status='PROPOSED' AND revoked_at IS NULL"
        const val RETAINED = """
            SELECT r.* FROM factoring_assignment_reviews r
              JOIN factoring_party_links p ON r.business_id=p.party_id AND r.facility_id=p.facility_id
               AND r.party_evidence=p.evidence_id AND r.evidence_version=p.evidence_version
             WHERE r.ceremony_id=? AND r.status='EXECUTED' AND r.revoked_at IS NULL
               AND r.decided_at <= statement_timestamp() AND statement_timestamp() < r.valid_until
               AND p.verified_at <= r.proposed_at AND statement_timestamp() < p.valid_until
        """
        const val INSERT = """
            INSERT INTO factoring_assignment_reviews (
                id, business_id, facility_id, request_id, offer_id, ceremony_id, document_id,
                authority_revision, party_evidence, evidence_version, original_sha256, agreement_binding,
                offer_until, directory_revision, legal_signers, valid_until, maker_account, maker_id,
                proposed_at, expires_at, status
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PROPOSED')
            ON CONFLICT DO NOTHING
        """
        const val VOTE = """
            UPDATE factoring_assignment_reviews
               SET status=?, checker_account=?, checker_id=?, decided_at=?, reason_code=?
             WHERE id=? AND ceremony_id=? AND authority_revision=? AND agreement_binding=?
               AND directory_revision=? AND maker_id=? AND status='PROPOSED' AND revoked_at IS NULL
        """
    }
}
private fun ResultSet.singleDecision(): AssignmentDecision? {
    if (!next()) return null
    val value = decision()
    check(!next())
    return value
}

private fun ResultSet.decision(): AssignmentDecision {
    val snapshot = AssignmentEvidence(
        baseline(),
        roster(),
        uuid("directory_revision"),
        time("valid_until"),
    )
    val state = ProposalState.valueOf(getString("status"))
    val decided = getTimestamp("decided_at")?.toInstant()
    return AssignmentDecision.fromBank(
        Proposal(
            id = uuid("id").toString(),
            action = snapshot,
            proposedBy = getString("maker_account"),
            proposerPersonId = uuid("maker_id").toString(),
            proposedAt = time("proposed_at"),
            state = state,
            decidedBy = getString("checker_account"),
            decidedByPersonId = getObject("checker_id", UUID::class.java)?.toString(),
            decidedAt = decided,
            decisionReason = getString("reason_code"),
            executedAt = decided.takeIf { state == ProposalState.EXECUTED },
            expiresAt = time("expires_at"),
        ),
    )
}

private fun ResultSet.roster(): List<UUID> {
    val ids = getArray("legal_signers")
    return try {
        (ids.array as Array<*>).map { it as UUID }
    } finally {
        ids.free()
    }
}

private fun ResultSet.uuid(name: String): UUID = getObject(name, UUID::class.java)
private fun ResultSet.time(name: String): Instant = getTimestamp(name).toInstant()

private fun ResultSet.baseline() = AssignmentCase(
    uuid("business_id"), UUID.fromString(getString("facility_id")), uuid("request_id"), uuid("offer_id"),
    uuid("ceremony_id"), uuid("document_id"), uuid("authority_revision"), uuid("party_evidence"),
    getLong("evidence_version"), getString("original_sha256"), getString("agreement_binding"), time("offer_until"),
)

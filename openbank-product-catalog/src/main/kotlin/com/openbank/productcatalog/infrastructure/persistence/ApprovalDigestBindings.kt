// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.productcatalog.application.CatalogConflictException
import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/**
 * The digest a draft's role approvals bind, and the lock version it was computed at if it is the legacy form.
 * [others] lists further digests that ALSO carry approvals on the draft: the set is split (#18049) and no binding
 * can be chosen without stranding approvals given under another, so approving and publishing refuse it.
 */
data class ApprovalBinding(val digest: String, val legacyLock: Long?, val others: List<String> = emptyList()) {
    val split: Boolean get() = others.isNotEmpty()
    val allDigests: List<String> get() = listOf(digest) + others
}

/** Which digest a draft's role approvals bind, current or legacy (#18049). */
@ApplicationScoped
class ApprovalDigestBindings(private val catalogJson: CatalogJson) {
    /**
     * The digest a draft's role approvals bind (#18049). [CatalogJson.approvalDigest] for every draft, except one
     * that holds approvals given under the legacy form, which bound the optimistic-lock version. A legacy approval
     * verifies at the lock version recorded for it in `catalog_revision_role_approval_legacy_locks` (V24), or, if it
     * has no record yet (given by a pre-#18049 pod during the rolling deployment), at the draft's current one:
     * [recordUnrecordedLegacy] records such approvals before any draft write moves the lock. Recorded and unrecorded
     * candidates are one selection: a draft write that leaves the approved content unchanged keeps them verifying,
     * and one that changes it invalidates them exactly as it would a current-form approval. The check is the exact
     * digest, so a write that changes the content and a later one that restores it byte for byte (C1, C2, C1) makes
     * approvals given on C1 verify again: they bound exactly that content, which is intended. While they verify,
     * the draft keeps collecting under the same digest, so its approval set and the digest frozen at publication
     * stay a single value (ADR-0394 D7, wrap, never rehash). If more than one candidate (legacy or current) carries
     * approvals, the binding is [ApprovalBinding.split] rather than a majority pick, which would strand the others.
     */
    fun forDraft(session: Mutiny.Session, revision: ProductRevision): Uni<ApprovalBinding> {
        val current = ApprovalBinding(catalogJson.approvalDigest(revision), null)
        return recordedLocks(session, revision.id).flatMap { locks ->
            digestCounts(session, revision.id).map { counts ->
                val legacy = (locks + revision.revision).distinct()
                    .map { lock ->
                        ApprovalBinding(catalogJson.approvalDigest(revision.copy(revision = lock), legacy = true), lock)
                    }
                    .filter { it.digest != current.digest }
                    .distinctBy { it.digest }
                val carrying = (listOf(current) + legacy).filter { (counts[it.digest] ?: 0) > 0 }
                when (carrying.size) {
                    0 -> current
                    1 -> carrying.single()
                    else -> carrying.first().copy(others = carrying.drop(1).map { it.digest })
                }
            }
        }
    }

    /**
     * Called by a draft write BEFORE it moves the lock: every legacy approval with no V24 record that verifies at
     * the draft's current lock version gets that version recorded, so the write cannot orphan it. A pre-#18049
     * approval can only have been computed at the lock version the draft held when it was given, and an
     * unrecorded one that does not verify now was already orphaned by an earlier write.
     */
    fun recordUnrecordedLegacy(session: Mutiny.Session, revision: ProductRevision): Uni<Int> {
        val legacy = catalogJson.approvalDigest(revision, legacy = true)
        if (legacy == catalogJson.approvalDigest(revision)) return Uni.createFrom().item(0)
        return session.createNativeQuery<Int>(
            "INSERT INTO catalog_revision_role_approval_legacy_locks (approval_id, lock_revision) " +
                "SELECT a.id, :lock FROM catalog_revision_role_approvals a " +
                "WHERE a.revision_id = :id AND a.digest = :digest AND NOT EXISTS " +
                "(SELECT 1 FROM catalog_revision_role_approval_legacy_locks l WHERE l.approval_id = a.id)",
        ).setParameter("lock", revision.revision).setParameter("id", revision.id).setParameter("digest", legacy)
            .executeUpdate()
    }

    private fun recordedLocks(session: Mutiny.Session, revisionId: UUID): Uni<List<Long>> =
        session.createNativeQuery<Any>(
            "SELECT DISTINCT l.lock_revision FROM catalog_revision_role_approval_legacy_locks l " +
                "JOIN catalog_revision_role_approvals a ON a.id = l.approval_id WHERE a.revision_id = :id",
        ).setParameter("id", revisionId).resultList.map { rows -> rows.map { (it as Number).toLong() } }

    private fun digestCounts(session: Mutiny.Session, revisionId: UUID): Uni<Map<String, Int>> =
        session.createNativeQuery<Any>(
            "SELECT digest, COUNT(*) FROM catalog_revision_role_approvals WHERE revision_id = :id GROUP BY digest",
        ).setParameter("id", revisionId).resultList.map { rows ->
            rows.associate { row -> (row as Array<*>).let { it[0] as String to (it[1] as Number).toInt() } }
        }

    fun recordLegacyLock(session: Mutiny.Session, approvalId: UUID, lock: Long?): Uni<Int> = if (lock == null) {
        Uni.createFrom().item(0)
    } else {
        session.flush().flatMap {
            session.createNativeQuery<Int>(
                "INSERT INTO catalog_revision_role_approval_legacy_locks (approval_id, lock_revision) " +
                    "VALUES (:approvalId, :lock)",
            ).setParameter("approvalId", approvalId).setParameter("lock", lock).executeUpdate()
        }
    }

    /** The role approvals given on [revisionId] under any of [digests]. */
    fun approvals(
        session: Mutiny.Session,
        revisionId: UUID,
        digests: List<String>,
    ): Uni<List<RevisionRoleApprovalEntity>> = if (digests.isEmpty()) {
        Uni.createFrom().item(emptyList())
    } else {
        session.createQuery(
            "FROM RevisionRoleApprovalEntity WHERE revisionId = :id AND digest IN :digests ORDER BY approvedAt, role",
            RevisionRoleApprovalEntity::class.java,
        ).setParameter("id", revisionId).setParameter("digests", digests).resultList
    }

    /**
     * [forDraft], refusing a split draft (409). An unchanged rewrite keeps the split (every binding still verifies),
     * and so does restoring content any of them approved, so the only way out is content never approved on this
     * draft. The detail names the roles holding approvals under each digest.
     */
    fun forUnsplitDraft(session: Mutiny.Session, revision: ProductRevision): Uni<ApprovalBinding> =
        forDraft(session, revision).flatMap { binding ->
            if (!binding.split) {
                Uni.createFrom().item(binding)
            } else {
                approvals(session, revision.id, binding.allDigests).map { rows ->
                    val detail = rows.groupBy { it.digest }.entries.joinToString("; ") { (digest, held) ->
                        "${digest.take(DIGEST_PREFIX)}: ${held.map { it.role }.sorted().joinToString(", ")}"
                    }
                    throw CatalogConflictException(
                        "approvals on this draft are split across digest bindings (#18049) [$detail]; " +
                            "change the draft content to a value never approved on this draft, then re-approve",
                    )
                }
            }
        }

    private companion object {
        const val DIGEST_PREFIX = 12
    }
}

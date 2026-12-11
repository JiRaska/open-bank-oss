// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.persistence

import com.openbank.productcatalog.domain.catalog.ProductRevision
import com.openbank.productcatalog.infrastructure.catalog.CatalogJson
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/** The digest a draft's role approvals bind, and the lock version it was computed at if it is the legacy form. */
data class ApprovalBinding(val digest: String, val legacyLock: Long?)

/** Which digest a draft's role approvals bind, current or legacy (#18049). */
@ApplicationScoped
class ApprovalDigestBindings(private val catalogJson: CatalogJson) {
    /**
     * The digest a draft's role approvals bind (#18049). [CatalogJson.approvalDigest] for every draft, except one
     * that holds approvals given under the legacy form, which bound the optimistic-lock version. A legacy approval
     * verifies at the lock version recorded for it in `catalog_revision_role_approval_legacy_locks` (V24), or, if it
     * has no record yet (given by a pre-#18049 pod during the rolling deployment), at the draft's current one:
     * [recordUnrecordedLegacy] records such approvals before any draft write moves the lock. Recorded and unrecorded
     * candidates are one selection, and the digest carrying the most approvals wins (ties: the newest lock), so a
     * draft write that leaves the approved content unchanged keeps them verifying, and one that changes it
     * invalidates them exactly as it would a current-form approval. While they verify, the draft keeps collecting
     * under the same digest, so its approval set and the digest frozen at publication stay a single value
     * (ADR-0394 D7, wrap, never rehash).
     */
    fun forDraft(session: Mutiny.Session, revision: ProductRevision): Uni<ApprovalBinding> {
        val current = ApprovalBinding(catalogJson.approvalDigest(revision), null)
        return recordedLocks(session, revision.id).flatMap { locks ->
            digestCounts(session, revision.id).map { counts ->
                (locks + revision.revision).distinct()
                    .map { lock ->
                        ApprovalBinding(catalogJson.approvalDigest(revision.copy(revision = lock), legacy = true), lock)
                    }
                    .filter { it.digest != current.digest && (counts[it.digest] ?: 0) > 0 }
                    .maxWithOrNull(compareBy<ApprovalBinding> { counts[it.digest] ?: 0 }.thenBy { it.legacyLock })
                    ?: current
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
}

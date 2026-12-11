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
     * that holds approvals given under the legacy form, which bound the optimistic-lock version. Their lock version
     * is recorded in `catalog_revision_role_approval_legacy_locks` (V24), so the legacy digest is recomputed at
     * THAT version, not at the draft's current one: a later draft write that leaves the approved content unchanged
     * keeps them verifying, while one that changes it invalidates them exactly as it would a current-form approval.
     * While they verify, the draft keeps collecting under the same legacy digest, so its approval set, and the
     * digest frozen at publication, stay a single value (ADR-0394 D7, wrap, never rehash).
     */
    fun forDraft(session: Mutiny.Session, revision: ProductRevision): Uni<ApprovalBinding> {
        val current = ApprovalBinding(catalogJson.approvalDigest(revision), null)
        return session.createNativeQuery<Any>(
            "SELECT DISTINCT l.lock_revision, a.digest FROM catalog_revision_role_approval_legacy_locks l " +
                "JOIN catalog_revision_role_approvals a ON a.id = l.approval_id WHERE a.revision_id = :id",
        ).setParameter("id", revision.id).resultList.map { rows ->
            rows.asSequence()
                .map { row -> (row as Array<*>).let { (it[0] as Number).toLong() to it[1] as String } }
                .map { (lock, stored) ->
                    ApprovalBinding(catalogJson.approvalDigest(revision.copy(revision = lock), legacy = true), lock)
                        .takeIf { it.digest == stored }
                }
                .filterNotNull()
                .sortedByDescending { it.legacyLock }
                .firstOrNull()
        }.flatMap { recorded ->
            if (recorded != null) Uni.createFrom().item(recorded) else unrecordedLegacy(session, revision, current)
        }
    }

    /**
     * A legacy approval with no V24 lock record, written by a pre-#18049 pod during a rolling deployment: it can
     * only have been computed at the draft's current lock version. A new approval on such a draft records that
     * version, which keeps the set verifying after the next draft write.
     */
    private fun unrecordedLegacy(
        session: Mutiny.Session,
        revision: ProductRevision,
        current: ApprovalBinding,
    ): Uni<ApprovalBinding> {
        val legacy = ApprovalBinding(catalogJson.approvalDigest(revision, legacy = true), revision.revision)
        if (legacy.digest == current.digest) return Uni.createFrom().item(current)
        return session.createNativeQuery<Any>(
            "SELECT 1 FROM catalog_revision_role_approvals WHERE revision_id = :id AND digest = :digest LIMIT 1",
        ).setParameter("id", revision.id).setParameter("digest", legacy.digest).resultList
            .map { rows -> if (rows.isEmpty()) current else legacy }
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

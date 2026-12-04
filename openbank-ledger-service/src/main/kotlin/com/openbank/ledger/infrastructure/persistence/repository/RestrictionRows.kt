// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.persistence.repository

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.LegalKind
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionIdentity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RestrictionSource
import com.openbank.libs.restriction.TippingOffClass
import io.smallrye.mutiny.Uni
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.util.UUID

/**
 * SQL shared by the projection writer, the posting fence and the permit issuer.
 *
 * Advisory-lock order (every transaction takes them in this order, so no cycle exists):
 * 1. journal watermark writer lock, SHARED (`JournalReadWatermark.lockWriter`; postings only);
 * 2. revocation key per account, sorted by account id: SHARED for postings, EXCLUSIVE for a
 *    revocation ([lockRevocationShared], [lockRevocation]);
 * 3. restriction-id lock ([lockRestriction]; projection writer only);
 * 4. restriction account lock, sorted by account id, EXCLUSIVE ([lock]).
 * A revocation takes 2 then 4 for ONE account and never 1; the watermark capture takes only 1.
 */
internal object RestrictionRows {
    private const val COLUMNS = "CAST(restriction_id AS text), CAST(account_id AS text), CAST(currency AS text), " +
        "source, legal_kind, revision, disposition, full_hold, limited_amount, protected_amount, " +
        "tipping_off, CAST(content_sha256 AS text), CAST(representation_ref AS text)"

    /** Same key for the projection writer, the fence and the issuer; held until commit. */
    fun lock(session: Mutiny.Session, accountId: UUID): Uni<Void> =
        session.createNativeQuery<Any>("SELECT CAST(pg_advisory_xact_lock(ledger_restriction_lock_key(:a)) AS text)")
            .setParameter("a", accountId).singleResult.replaceWithVoid()

    /**
     * Revocation key, separate from the restriction lock so an unenrolled account's debit still
     * never waits on the restriction lock. The fence takes it SHARED for every debited account
     * (memory only, no row); a revocation takes it EXCLUSIVE, so it waits for in-flight debits to
     * commit before reading the journal, and every later debit sees its tombstone. Order: always
     * BEFORE the restriction lock.
     */
    fun lockRevocationShared(session: Mutiny.Session, accountId: UUID): Uni<Void> = session.createNativeQuery<Any>(
        "SELECT CAST(pg_advisory_xact_lock_shared(hashtextextended('ledger-revocation:' || CAST(:a AS text), 381)) AS text)",
    ).setParameter("a", accountId.toString()).singleResult.replaceWithVoid()

    fun lockRevocation(session: Mutiny.Session, accountId: UUID): Uni<Void> = session.createNativeQuery<Any>(
        "SELECT CAST(pg_advisory_xact_lock(hashtextextended('ledger-revocation:' || CAST(:a AS text), 381)) AS text)",
    ).setParameter("a", accountId.toString()).singleResult.replaceWithVoid()

    /** Serialises writers of one restriction id. Always taken BEFORE the account lock. */
    fun lockRestriction(session: Mutiny.Session, restrictionId: UUID): Uni<Void> = session.createNativeQuery<Any>(
        "SELECT CAST(pg_advisory_xact_lock(hashtextextended('ledger-restriction-id:' || CAST(:id AS text), 381)) AS text)",
    ).setParameter("id", restrictionId.toString()).singleResult.replaceWithVoid()

    fun accountRevision(session: Mutiny.Session, accountId: UUID): Uni<Long?> =
        session.createNativeQuery<Any>("SELECT revision FROM ledger_restriction_account WHERE account_id = :a")
            .setParameter("a", accountId).resultList
            .map { rows -> rows.firstOrNull()?.let { (it as Number).toLong() } }

    fun byId(session: Mutiny.Session, restrictionId: UUID): Uni<Restriction?> =
        session.createNativeQuery<Any>("SELECT $COLUMNS FROM ledger_restriction WHERE restriction_id = :id")
            .setParameter("id", restrictionId).resultList
            .map { rows -> rows.firstOrNull()?.let { toRestriction(it) } }

    /** PENDING and HOLD rows of one account. Released tombstones never block. */
    fun active(session: Mutiny.Session, accountId: UUID): Uni<List<Restriction>> = session.createNativeQuery<Any>(
        "SELECT $COLUMNS FROM ledger_restriction WHERE account_id = :a AND disposition <> 'RELEASE'",
    ).setParameter("a", accountId).resultList.map { rows -> rows.map(::toRestriction) }

    /** Reads the row in [COLUMNS] order, one column per call, so no position is a literal. */
    private fun toRestriction(row: Any?): Restriction {
        @Suppress("UNCHECKED_CAST")
        val c = (row as Array<Any?>).iterator()
        val restrictionId = UUID.fromString(c.next() as String)
        val accountId = UUID.fromString(c.next() as String)
        val currency = (c.next() as? String)?.let(CurrencyCode::of)
        val source = RestrictionSource.valueOf(c.next() as String)
        val legalKind = (c.next() as? String)?.let(LegalKind::valueOf)
        val revision = (c.next() as Number).toLong()
        val disposition = RestrictionDisposition.valueOf(c.next() as String)
        val full = c.next() as Boolean
        val limited = (c.next() as? BigDecimal)?.let { RestrictionAmount.Limited(it, checkNotNull(currency)) }
        val protected = (c.next() as? BigDecimal)?.let { RestrictionAmount.Limited(it, checkNotNull(currency)) }
        val scope = if (currency ==
            null
        ) {
            RestrictionScope.Account(accountId)
        } else {
            RestrictionScope.Pocket(accountId, currency)
        }
        return Restriction(
            identity = RestrictionIdentity(restrictionId, source, scope, legalKind),
            revision = revision,
            disposition = disposition,
            amount = if (full) RestrictionAmount.Full else limited,
            protectedAmount = protected,
            tippingOff = TippingOffClass.valueOf(c.next() as String),
            contentSha256 = c.next() as String,
            representationRef = (c.next() as? String)?.let(UUID::fromString),
        )
    }
}

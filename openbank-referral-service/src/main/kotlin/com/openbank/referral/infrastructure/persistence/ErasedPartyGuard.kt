// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.referral.infrastructure.persistence

import com.openbank.libs.gdpr.ErasedParties
import com.openbank.referral.domain.ReferralConflictException
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import java.util.UUID

/** Runs [write] in one transaction, or refuses it when one of [partyIds] is erased. */
internal fun <T> storeFor(vararg partyIds: UUID, write: () -> Uni<T>): Uni<T> = Panache.withTransaction {
    Panache.getSession().flatMap { session ->
        ErasedParties.erasedAmong(session, partyIds.toList()).chain { erased ->
            if (erased.isNotEmpty()) throw ReferralConflictException("a party of this referral has been erased")
            write()
        }
    }
}

private val PARTY_ID = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

/** Audit text is free text: an erased id in it becomes `erased`, and the entry itself is still written. */
internal fun storeAudit(texts: List<String>, write: (List<String>) -> Uni<*>): Uni<Void> = Panache.withTransaction {
    val ids = texts.flatMap { text -> PARTY_ID.findAll(text).map { UUID.fromString(it.value) } }
    Panache.getSession().flatMap { session ->
        ErasedParties.erasedAmong(session, ids).chain { erased ->
            write(texts.map { text -> erased.fold(text) { t, id -> t.replace("$id", "erased", ignoreCase = true) } })
        }
    }.replaceWithVoid()
}

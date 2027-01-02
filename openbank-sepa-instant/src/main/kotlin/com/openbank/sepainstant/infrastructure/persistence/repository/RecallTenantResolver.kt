// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.persistence.repository

import com.openbank.libs.authz.ResourceTenantResolver
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/** Read only the original payment's scope. Neither the requester nor a review can supply it. */
@ApplicationScoped
class RecallTenantResolver(private val sessions: Mutiny.SessionFactory) : ResourceTenantResolver {
    override suspend fun resolve(action: String, resourceId: String): String? {
        if (action != "sctInstPayment.recall") return null
        val id = runCatching { UUID.fromString(resourceId) }.getOrNull() ?: return null
        if (!id.toString().equals(resourceId, ignoreCase = true)) return null
        return sessions.withSession { session ->
            session.createQuery(
                "SELECT p.originatingTenant FROM SctInstPaymentEntity p " +
                    "WHERE p.paymentId = :id AND p.originatingTenant IS NOT NULL",
                String::class.java,
            ).setParameter("id", id).singleResultOrNull
        }.awaitSuspending()
    }
}

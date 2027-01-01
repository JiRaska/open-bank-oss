// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.authz.ResourceTenantResolver
import jakarta.enterprise.context.ApplicationScoped

private val tenantBoundActions = setOf("transaction.reverse", "transaction.sweep")

/** Both decision routes address the approval, not a transaction ID or a tenant supplied by the checker. */
@ApplicationScoped
class TransactionApprovalTenantResolver(private val store: ApprovalStore) : ResourceTenantResolver {
    override suspend fun resolve(action: String, resourceId: String): String? {
        if (action != "transaction.approval.decide" || resourceId.isBlank()) return null
        val row = store.find(resourceId) ?: return null
        val pending = row.id == resourceId && row.action in tenantBoundActions && row.status == ApprovalStatus.PENDING
        val humanMaker = row.makerActorKind == MakerActorKind.HUMAN &&
            row.makerId.isNotBlank() &&
            !row.makerPersonId.isNullOrBlank()
        return row.tenant?.takeIf { pending && humanMaker && !row.resourceId.isNullOrBlank() && it.isNotBlank() }
    }
}

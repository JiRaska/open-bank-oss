// SPDX-License-Identifier: Apache-2.0
package com.openbank.libs.authz

import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.ForbiddenException
import org.eclipse.microprofile.jwt.JsonWebToken

/** Resolve the stored owner independently of the caller. Never take a tenant from the command. */
fun interface ResourceTenantResolver {
    suspend fun resolve(action: String, resourceId: String): String?
}

/** Scalar claim managed by the staff issuer. No default, trimming, header or role inference. */
object VerifiedTenant {
    private val canonical = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")

    fun from(identity: SecurityIdentity): String? {
        val token = identity.principal as? JsonWebToken ?: return null
        if (!ServiceAccountIdentity.isInteractiveHumanToken(token)) return null
        if (StaffIdentities.personOf(identity).isNullOrBlank()) return null
        val tenant = runCatching { token.getClaim<Any?>("tenant") }.getOrNull() as? String
        return tenant?.takeIf { canonical.matches(it) }
    }
}

internal object ApprovalTenant {
    private const val RECALL = "sctInstPayment.recall"
    private const val DISPOSITION = "transaction.approval.decide"

    fun scoped(action: String): Boolean =
        action == RECALL || action == "transaction.reverse" || action == "transaction.sweep"

    fun requireStaffTenant(identity: SecurityIdentity): String =
        VerifiedTenant.from(identity) ?: throw ForbiddenException()

    fun visible(row: PendingApproval, staffTenant: String?): Boolean =
        !scoped(row.action) || (staffTenant != null && staffTenant == row.tenant)

    fun checkAccess(row: PendingApproval, identity: SecurityIdentity) {
        if (scoped(row.action) && !visible(row, VerifiedTenant.from(identity))) throw ForbiddenException()
    }

    private fun requireResource(query: AuthzQuery): ResourceRef = query.resource ?: throw ForbiddenException()

    suspend fun bind(
        query: AuthzQuery,
        identity: SecurityIdentity,
        resolvers: Instance<ResourceTenantResolver>?,
    ): AuthzQuery {
        // The base operator-on-own-tenant rule covers many verbs. Never send these attributes
        // for related verbs such as read, list or transaction creation.
        if (query.action != RECALL && query.action != DISPOSITION) return query
        if (query.principal.type != "HUMAN" || query.principal.serviceAccount) throw ForbiddenException()
        val tenant = requireStaffTenant(identity)
        val resource = requireResource(query)
        val owner = resolvers?.takeIf { it.isResolvable }?.get()?.resolve(query.action, resource.id)
        if (owner != tenant) throw ForbiddenException()
        return query.copy(
            principal = query.principal.copy(attributes = query.principal.attributes + ("tenant" to tenant)),
            resource = resource.copy(tenant = owner),
        )
    }
}

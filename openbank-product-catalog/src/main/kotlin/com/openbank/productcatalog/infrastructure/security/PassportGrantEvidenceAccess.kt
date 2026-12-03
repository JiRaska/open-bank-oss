// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.security

import com.openbank.libs.security.StaffIdentities
import io.quarkus.security.identity.SecurityIdentity
import jakarta.enterprise.context.RequestScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken

/**
 * Who may see a passport grant's decision evidence (proposer, approver, reasons, revoker, evidence
 * reference). It is the same staff gate the grant write endpoints use (`PassportGrantResource.requireStaff`:
 * Admin UI client, no `ROLE_API`, MFA, a stable person identity, no service or agent account) together
 * with catalogue PUBLISH or a configured approval authority, both re-derived from this exact JWT's scope
 * claim. A catalogue READ scope or a raw realm role is never enough, and no machine client qualifies.
 */
@RequestScoped
class PassportGrantEvidenceAccess(
    private val identity: SecurityIdentity,
    private val scopeMapper: CatalogScopeRoleMapper,
    @ConfigProperty(name = "openbank.catalog.security.scope-claim", defaultValue = "scope")
    private val scopeClaim: String,
) {
    fun mayReadDecisionEvidence(): Boolean {
        val token = identity.principal as? JsonWebToken ?: return false
        val subject = token.subject ?: token.getClaim<String>("sub")
        val username = token.getClaim<String>("preferred_username").orEmpty()
        val staff = StaffIdentities.from(token)
        val humanToken = token.getClaim<String>("azp") == ADMIN_UI_CLIENT &&
            staff.strongAuth &&
            staff.person != null &&
            !subject.isNullOrBlank() &&
            username.isNotBlank() &&
            !username.startsWith("service-account-") &&
            !username.startsWith("agent:") &&
            !subject.startsWith("agent:") &&
            "ROLE_API" !in identity.roles
        val readers = scopeMapper.approvalAuthorities + CatalogRoles.PUBLISH
        return humanToken && scopeMapper.roles(token.getClaim<Any?>(scopeClaim), identity.roles).any { it in readers }
    }

    private companion object {
        const val ADMIN_UI_CLIENT = "openbank-admin-ui"
    }
}

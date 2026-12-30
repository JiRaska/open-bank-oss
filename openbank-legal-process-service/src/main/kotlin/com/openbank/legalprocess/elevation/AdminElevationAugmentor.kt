// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.legalprocess.reply.LEGAL_RESTRICTED
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.AuthenticationRequestContext
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.identity.SecurityIdentityAugmentor
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped

/**
 * ADR-0406 D3: the elevation is a SERVER-SIDE record, never a Keycloak role. For a verified human
 * ADMIN with a live record, this adds the record's legal roles to the request's identity (so the
 * service's @RolesAllowed / hasRole checks see them) and sets [ELEVATION_ATTRIBUTE], which
 * libs-runtime forwards to OPA so `rest.rego` can veto an expired, machine-held, out-of-scope or
 * READ-only-violating use. Flag off ⇒ the identity is returned untouched, so an ADMIN stays denied.
 */
@ApplicationScoped
internal class AdminElevationAugmentor(
    private val settings: AdminElevationSettings,
    private val store: PostgresAdminElevationStore,
) : SecurityIdentityAugmentor {

    override fun augment(identity: SecurityIdentity, context: AuthenticationRequestContext): Uni<SecurityIdentity> {
        if (!eligible(settings.enabled, identity)) return Uni.createFrom().item(identity)
        val subject = elevationSubject(identity) ?: return Uni.createFrom().item(identity)
        return context.runBlocking { elevate(identity, store.live(subject)) }
    }

    companion object {
        /** A machine principal can never elevate, whatever roles its client carries. */
        internal fun eligible(enabled: Boolean, identity: SecurityIdentity): Boolean = enabled &&
            !identity.isAnonymous &&
            identity.hasRole(ROLE_ADMIN) &&
            ServiceAccountIdentity.isHumanStaff(identity)

        internal fun elevate(identity: SecurityIdentity, live: AdminElevation?): SecurityIdentity {
            if (live == null || live.subject != elevationSubject(identity)) return identity
            if (live.restricted && !live.restrictedGranted()) return identity
            val roles = live.roles.filter { it in ELEVATABLE_ROLES }
            // ADR-0406 D7: legal:restricted is added ONLY for an approved restricted record. It is
            // never in ELEVATABLE_ROLES and never implied by WRITE or by the legal roles above.
            val granted = if (live.restrictedGranted()) roles + LEGAL_RESTRICTED else roles
            return QuarkusSecurityIdentity.builder(identity)
                .addRoles(granted.toSet())
                .addAttribute(
                    ELEVATION_ATTRIBUTE,
                    mapOf(
                        "id" to live.id.toString(),
                        "expires_at" to live.expiresAt!!.epochSecond,
                        "roles" to roles,
                        "access" to live.access.name,
                        "restricted" to live.restrictedGranted(),
                        "restricted_case_id" to live.restrictedCaseId?.takeIf { live.restrictedGranted() }?.toString(),
                        "approved" to (live.approvedBy != null && live.approvedBy != live.subject),
                        "granted_at" to live.grantedAt?.epochSecond,
                    ),
                )
                .addAttribute(ELEVATION_RECORD_ATTRIBUTE, live)
                .build()
        }
    }
}

/** The full record, for the audit and the restricted-receipt rule only (never sent to OPA). */
internal const val ELEVATION_RECORD_ATTRIBUTE = "openbank.admin-elevation.record"

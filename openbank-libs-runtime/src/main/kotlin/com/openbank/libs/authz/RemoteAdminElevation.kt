// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.libs.authz

import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Instant

/**
 * ADR-0406 slice 2: a live elevation exactly as legal-process reported it to a service that hosts
 * elevated legal actions (account, balance). Only ever built from legal-process's machine
 * response, never from anything the browser sent.
 */
data class VerifiedAdminElevation(
    val id: String,
    val subject: String,
    val roles: List<String>,
    val access: String,
    val expiresAt: Instant,
)

/**
 * The shared half of a remote elevation (ADR-0406 slice 2). Each hosting service keeps its own
 * `AdminElevationAugmentor` (it owns the REST client to legal-process) and calls [elevate]; the
 * result carries [ADMIN_ELEVATION_IDENTITY_ATTRIBUTE] in the same shape legal-process's own
 * augmentor sets, so libs-runtime forwards it to OPA and the shared `rest.rego` vetoes apply
 * unchanged (expiry, machine, READ scope, excluded actions).
 *
 * Every check here fails closed: anything unexpected returns the identity untouched, and an
 * un-elevated ADMIN holds no legal role, so the request is denied.
 */
object RemoteAdminElevation {
    const val ROLE_ADMIN = "ROLE_ADMIN"

    /** The full verified record, for the hosting service's audit filter only (never sent to OPA). */
    const val VERIFIED_ATTRIBUTE = "openbank.admin-elevation.verified"

    /** Mirrors legal-process ELEVATABLE_ROLES and rules.yaml admin_elevation.elevatable_roles. */
    val ELEVATABLE_ROLES: Set<String> = linkedSetOf(
        "ROLE_LEGAL_INTAKE",
        "ROLE_LEGAL_OFFICER",
        "ROLE_LEGAL_APPROVER",
        "ROLE_LEGAL_COUNSEL",
        "ROLE_LEGAL_SUPERVISOR",
    )

    private val ACCESS = setOf("READ", "WRITE")

    /** The verified token's `sub`, never `preferred_username`; null means "cannot elevate". */
    fun subject(identity: SecurityIdentity?): String? =
        runCatching { (identity?.principal as? JsonWebToken)?.subject }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Only a verified human ADMIN with a `sub`, and only while the service's flag is on. */
    fun eligible(enabled: Boolean, identity: SecurityIdentity): Boolean = enabled &&
        !identity.isAnonymous &&
        identity.hasRole(ROLE_ADMIN) &&
        ServiceAccountIdentity.isHumanStaff(identity) &&
        subject(identity) != null

    /**
     * Adds the verified record's legal roles and the OPA attribute to [identity]. Untouched when
     * the record is absent, belongs to another subject, is expired at [now], has an unknown access
     * level, or names no elevatable role.
     */
    fun elevate(identity: SecurityIdentity, verified: VerifiedAdminElevation?, now: Instant): SecurityIdentity {
        if (verified == null) return identity
        val subject = subject(identity) ?: return identity
        if (verified.subject != subject || !now.isBefore(verified.expiresAt) || verified.access !in ACCESS) {
            return identity
        }
        if (verified.id.isBlank() || verified.roles.isEmpty() || !verified.roles.all { it in ELEVATABLE_ROLES }) {
            return identity
        }
        return QuarkusSecurityIdentity.builder(identity)
            .addRoles(verified.roles.toSet())
            .addAttribute(
                ADMIN_ELEVATION_IDENTITY_ATTRIBUTE,
                mapOf(
                    "id" to verified.id,
                    "expires_at" to verified.expiresAt.epochSecond,
                    "roles" to verified.roles,
                    "access" to verified.access,
                ),
            )
            .addAttribute(VERIFIED_ATTRIBUTE, verified)
            .build()
    }

    /** The record [elevate] attached, or null for a request not made under an elevation. */
    fun verified(identity: SecurityIdentity?): VerifiedAdminElevation? =
        runCatching { identity?.getAttribute<Any?>(VERIFIED_ATTRIBUTE) as? VerifiedAdminElevation }.getOrNull()
}

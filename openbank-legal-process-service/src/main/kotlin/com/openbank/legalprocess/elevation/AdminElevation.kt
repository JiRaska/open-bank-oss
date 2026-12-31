// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.fasterxml.jackson.annotation.JsonProperty
import com.openbank.legalprocess.review.LEGAL_APPROVER
import com.openbank.legalprocess.review.LEGAL_COUNSEL
import com.openbank.legalprocess.review.LEGAL_INTAKE
import com.openbank.legalprocess.review.LEGAL_OFFICER
import com.openbank.legalprocess.review.LEGAL_SUPERVISOR
import io.quarkus.security.identity.SecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal const val ROLE_ADMIN = "ROLE_ADMIN"

/**
 * The roles an ADMIN may take over (ADR-0406 D2). `legal:restricted` (tipping-off, criminal and FIU
 * bases) is deliberately NOT here: it is never a role an elevation names. It is reachable only
 * through the separate, explicit `restricted` scope flag (ADR-0406 D7), which always needs a second
 * person's approval and has a shorter TTL. Widening this set is an ADR amendment, not a config change.
 */
internal val ELEVATABLE_ROLES =
    linkedSetOf(LEGAL_INTAKE, LEGAL_OFFICER, LEGAL_APPROVER, LEGAL_COUNSEL, LEGAL_SUPERVISOR)

internal const val MIN_REASON_LENGTH = 20
internal const val MAX_REASON_LENGTH = 2000
internal val TICKET_REF = Regex("^(#[0-9]+|[A-Z][A-Z0-9]+-[0-9]+)$")

/** Identity attribute the augmentor sets; libs-runtime forwards it to OPA as `admin_elevation_*`. */
internal const val ELEVATION_ATTRIBUTE = com.openbank.libs.authz.ADMIN_ELEVATION_IDENTITY_ATTRIBUTE

internal enum class ElevationAccess { READ, WRITE }

internal enum class ElevationStatus { PENDING_APPROVAL, ACTIVE, ENDED }

internal data class AdminElevation(
    val id: UUID,
    val subject: String,
    val roles: List<String>,
    val access: ElevationAccess,
    val reason: String,
    val ticketRef: String,
    val status: ElevationStatus,
    val requestedAt: Instant,
    val approvedBy: String?,
    val grantedAt: Instant?,
    val expiresAt: Instant?,
    /** ADR-0406 D7: the tipping-off scope. Never implied by WRITE or by any legal role. */
    val restricted: Boolean = false,
    /** `preferred_username` at request time, for display only. Every check compares [subject]. */
    val username: String? = null,
    /** The single case approved for restricted access. Legacy null scopes grant nothing. */
    @get:JsonProperty("caseId")
    val restrictedCaseId: UUID? = null,
) {
    fun liveAt(now: Instant): Boolean {
        if (status != ElevationStatus.ACTIVE || expiresAt == null) return false
        if (!now.isBefore(expiresAt)) return false
        return !restricted || restrictedGranted()
    }

    /** The checker must acknowledge precisely the scope stored by the requester. */
    fun acknowledgesScope(acknowledgedRestricted: Boolean, acknowledgedCaseId: UUID?): Boolean {
        if (restricted != acknowledgedRestricted || restrictedCaseId != acknowledgedCaseId) return false
        return restricted == (restrictedCaseId != null)
    }

    /**
     * The restricted scope is usable only when a DIFFERENT person approved it. Checked here as well as
     * in the table and in rest.rego, so a row written by any other path still grants nothing restricted.
     */
    fun restrictedGranted(): Boolean {
        if (!restricted || restrictedCaseId == null) return false
        return approvedBy != null && approvedBy != subject
    }

    /** A request nobody decided within [PENDING_TTL] can no longer be approved or rejected. */
    fun decidableAt(now: Instant): Boolean =
        status == ElevationStatus.PENDING_APPROVAL && now.isBefore(requestedAt.plus(PENDING_TTL))
}

private const val PENDING_TTL_MINUTES = 60L

/** ADR-0406 D2: how long a request waits for a second admin before it expires. */
internal val PENDING_TTL: Duration = Duration.ofMinutes(PENDING_TTL_MINUTES)

/** A request validated against ADR-0406 D1/D2; every failure is a 400 with this message. */
internal data class ElevationRequest(
    val reason: String,
    val ticketRef: String,
    val roles: List<String>,
    val access: ElevationAccess,
    val restricted: Boolean = false,
    val caseId: UUID? = null,
) {
    companion object {
        fun validate(
            reason: String?,
            ticketRef: String?,
            roles: List<String>?,
            access: String?,
            restricted: Boolean? = null,
            caseId: UUID? = null,
        ): ElevationRequest {
            val r = reason?.trim()
            require(!r.isNullOrEmpty()) { "reason is required" }
            require(r.length in MIN_REASON_LENGTH..MAX_REASON_LENGTH) {
                "reason must be $MIN_REASON_LENGTH..$MAX_REASON_LENGTH characters"
            }
            val t = ticketRef?.trim()
            require(!t.isNullOrEmpty()) { "ticketRef is required" }
            require(TICKET_REF.matches(t)) { "ticketRef must be an issue (#123) or ticket key (ABC-123)" }
            val rs = roles.orEmpty().distinct()
            require(rs.isNotEmpty()) { "roles must name at least one legal role" }
            require(rs.all { it in ELEVATABLE_ROLES }) { "roles may only name ${ELEVATABLE_ROLES.joinToString()}" }
            val a = requireNotNull(access?.let { v -> ElevationAccess.entries.firstOrNull { it.name == v } }) {
                "access must be READ or WRITE"
            }
            require((restricted == true) == (caseId != null)) { "restricted access requires exactly one caseId" }
            val effectiveAccess = if (restricted == true) ElevationAccess.READ else a
            return ElevationRequest(r, t, rs, effectiveAccess, restricted == true, caseId)
        }
    }
}

/**
 * The stable user id an elevation binds to: the verified token's `sub`, never `preferred_username`.
 * A username can be renamed or re-issued to another person; `sub` cannot, so an elevation never
 * follows a name to a different human. Null (no verified JWT, blank sub) means "cannot elevate".
 */
internal fun elevationSubject(identity: SecurityIdentity?): String? =
    runCatching { (identity?.principal as? JsonWebToken)?.subject }.getOrNull()?.takeIf { it.isNotBlank() }

/** The requester's `preferred_username`, shown beside the `sub` in the approver inbox. Never compared. */
internal fun elevationUsername(identity: SecurityIdentity?): String? =
    runCatching { (identity?.principal as? JsonWebToken)?.getClaim<String>("preferred_username") }.getOrNull()
        ?.takeIf { it.isNotBlank() }?.take(MAX_USERNAME)

private const val MAX_USERNAME = 256

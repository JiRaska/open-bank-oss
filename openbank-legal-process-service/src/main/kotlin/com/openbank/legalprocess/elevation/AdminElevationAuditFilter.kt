// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.Priority
import jakarta.inject.Inject
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.Provider
import org.jboss.logging.Logger

/**
 * ADR-0406 D4: every request carrying an elevation is checked against the current row and audited
 * before authorization and the resource run. Admitted requests are counted. Fail closed: a stale
 * or unbound elevation is refused, and an audit-write failure never serves the request unaudited.
 */
/**
 * Before authorization filters, so a request OPA later refuses is on record as attempted. `@RolesAllowed`
 * runs earlier still; [AdminElevationRefusalAudit] covers its refusals.
 */
private const val AUDIT_FILTER_PRIORITY = Priorities.AUTHORIZATION - 10

@Provider
@Priority(AUDIT_FILTER_PRIORITY)
internal class AdminElevationAuditFilter : ContainerRequestFilter {
    @Inject
    lateinit var identity: SecurityIdentity

    @Inject
    lateinit var store: PostgresAdminElevationStore

    @Inject
    lateinit var metrics: AdminElevationMetrics

    @Suppress("TooGenericExceptionCaught")
    override fun filter(request: ContainerRequestContext) {
        val elevation = identity.getAttribute<AdminElevation>(ELEVATION_RECORD_ATTRIBUTE) ?: return
        try {
            val admitted = store.recordUse(
                elevation,
                elevationSubject(identity).orEmpty(),
                request.method,
                if (elevation.restricted) pathWithOffset(request) else request.uriInfo.path,
                if (elevation.restricted) caseIdOf(request) else null,
            )
            if (!admitted) {
                request.abortWith(Response.status(Response.Status.FORBIDDEN).build())
                return
            }
        } catch (e: Exception) {
            log.errorf("admin elevation audit write failed, refusing request: %s", e.javaClass.simpleName)
            request.abortWith(Response.status(Response.Status.SERVICE_UNAVAILABLE).build())
            return
        }
        metrics.admitted(elevation.access)
        if (elevation.restrictedGranted()) metrics.restrictedAdmitted()
    }

    internal companion object {
        /**
         * The case a restricted read touched, for the audit row (ADR-0406 D7): the `caseId` path
         * parameter only, and only when it is a UUID. Never a query string, a body or a response.
         */
        fun caseIdOf(request: ContainerRequestContext): java.util.UUID? =
            request.uriInfo.pathParameters?.getFirst("caseId")
                ?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }

        /** A restricted list read is recorded with its numeric page offset; no other query value is. */
        fun pathWithOffset(request: ContainerRequestContext): String {
            val offset = request.uriInfo.queryParameters?.getFirst("offset")?.toIntOrNull()
            return request.uriInfo.path + offset?.let { "?offset=$it" }.orEmpty()
        }

        val log: Logger = Logger.getLogger(AdminElevationAuditFilter::class.java)
    }
}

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
 * ADR-0406 D4: every request made under an elevation is written to the hash-chained log BEFORE the
 * resource runs, and counted (`openbank_legal_admin_elevation_requests_total`, alerted on any use).
 * Fail closed: if the audit row cannot be written the request is refused, never served unaudited.
 */
/** Before authorization filters, so even a request later refused is on record as attempted. */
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
            store.recordUse(elevation, request.method, request.uriInfo.path)
        } catch (e: Exception) {
            log.errorf("admin elevation audit write failed, refusing request: %s", e.javaClass.simpleName)
            request.abortWith(Response.status(Response.Status.SERVICE_UNAVAILABLE).build())
            return
        }
        metrics.served(elevation.access)
    }

    private companion object {
        val log: Logger = Logger.getLogger(AdminElevationAuditFilter::class.java)
    }
}

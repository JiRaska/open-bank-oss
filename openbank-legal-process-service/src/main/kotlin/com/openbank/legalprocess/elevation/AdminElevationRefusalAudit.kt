// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import io.quarkus.security.spi.runtime.AuthorizationFailureEvent
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.ObservesAsync
import org.jboss.logging.Logger
import java.util.UUID

/**
 * ADR-0406 D4: Quarkus evaluates `@RolesAllowed` before any JAX-RS request filter, so a request
 * refused there never reaches [AdminElevationAuditFilter]. This records that attempt. It runs after
 * the refusal, on a worker thread: nothing was served, so unlike the filter it cannot fail closed,
 * and a failed write is logged.
 */
@ApplicationScoped
internal class AdminElevationRefusalAudit(private val store: PostgresAdminElevationStore) {
    @Suppress("TooGenericExceptionCaught")
    fun refused(@ObservesAsync event: AuthorizationFailureEvent) {
        val identity = event.securityIdentity ?: return
        val elevation = identity.getAttribute<AdminElevation>(ELEVATION_RECORD_ATTRIBUTE) ?: return
        val request = event.eventProperties[RoutingContext::class.java.name] as? RoutingContext
        try {
            store.recordUse(
                elevation,
                elevationSubject(identity).orEmpty(),
                request?.request()?.method()?.name() ?: "UNKNOWN",
                request?.normalizedPath() ?: "unknown",
                if (elevation.restricted) caseIdIn(request?.normalizedPath().orEmpty()) else null,
            )
        } catch (e: Exception) {
            log.errorf("admin elevation audit write failed for a refused request: %s", e.javaClass.simpleName)
        }
    }

    internal companion object {
        private val CASE_PATH = Regex("^/api/v1/legal-cases/([0-9a-fA-F-]{36})(?:/|$)")

        /** The refusal precedes JAX-RS path matching, so the `caseId` segment is read from the path (ADR-0406 D7). */
        fun caseIdIn(path: String): UUID? = CASE_PATH.find(path)?.groupValues?.get(1)
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }

        private val log: Logger = Logger.getLogger(AdminElevationRefusalAudit::class.java)
    }
}

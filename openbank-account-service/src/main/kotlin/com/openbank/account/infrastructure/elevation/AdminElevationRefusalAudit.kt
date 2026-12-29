// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.account.infrastructure.elevation

import com.openbank.libs.authz.RemoteAdminElevation
import io.quarkus.security.spi.runtime.AuthorizationFailureEvent
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.ObservesAsync
import org.jboss.logging.Logger
import java.time.Duration

/**
 * ADR-0406 D4: Quarkus evaluates `@RolesAllowed` before any JAX-RS request filter, so an elevated
 * request refused there never reaches [AdminElevationAuditFilter]. This records that attempt at
 * legal-process. It runs after the refusal, on a worker thread: nothing was served, so unlike the
 * filter it cannot fail closed, and a failed write is logged.
 */
@ApplicationScoped
class AdminElevationRefusalAudit(private val verifier: AdminElevationVerifier) {
    fun refused(@ObservesAsync event: AuthorizationFailureEvent) {
        val elevation = RemoteAdminElevation.verified(event.securityIdentity) ?: return
        val request = event.eventProperties[RoutingContext::class.java.name] as? RoutingContext
        val method = request?.request()?.method()?.name() ?: return
        runCatching { verifier.admit(elevation, method, request.normalizedPath()).await().atMost(TIMEOUT) }
            .onFailure { e ->
                log.errorf("admin elevation audit write failed for a refused request: %s", e.javaClass.simpleName)
            }
    }

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(10)
        val log: Logger = Logger.getLogger(AdminElevationRefusalAudit::class.java)
    }
}

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.account.infrastructure.elevation

import com.openbank.libs.authz.RemoteAdminElevation
import io.quarkus.security.identity.CurrentIdentityAssociation
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Response
import org.jboss.logging.Logger
import org.jboss.resteasy.reactive.server.ServerRequestFilter

/**
 * ADR-0406 D4 / slice 2: every request served under an elevation is admitted by legal-process,
 * which re-checks the record (live, same subject) and appends it to the elevation's hash chain
 * before the resource runs. Fail closed: refused ⇒ 403; legal-process unreachable or erroring ⇒
 * 503, never an unaudited elevated request.
 */
class AdminElevationAuditFilter(
    private val identities: CurrentIdentityAssociation,
    private val verifier: AdminElevationVerifier,
) {
    @ServerRequestFilter(priority = Priorities.AUTHORIZATION - 10)
    fun admit(request: ContainerRequestContext): Uni<Response?> = identities.deferredIdentity.flatMap { identity ->
        val elevation = RemoteAdminElevation.verified(identity)
            ?: return@flatMap Uni.createFrom().nullItem<Response?>()
        verifier.admit(elevation, request.method, request.uriInfo.path)
            .map<Response?> { admitted ->
                if (admitted) {
                    log.infof(
                        "admin elevation %s (%s) admitted %s %s",
                        elevation.id,
                        elevation.access,
                        request.method,
                        request.uriInfo.path,
                    )
                    null
                } else {
                    Response.status(Response.Status.FORBIDDEN).build()
                }
            }
            .onFailure().recoverWithItem { e ->
                log.errorf("admin elevation audit unavailable, refusing request: %s", e.javaClass.simpleName)
                Response.status(Response.Status.SERVICE_UNAVAILABLE).build()
            }
    }

    private companion object {
        val log: Logger = Logger.getLogger(AdminElevationAuditFilter::class.java)
    }
}

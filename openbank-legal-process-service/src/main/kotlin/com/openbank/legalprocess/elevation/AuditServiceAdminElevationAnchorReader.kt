// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.elevation

import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient

@RegisterRestClient(configKey = "audit-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("audit-anchor")
@Path("/api/v1/audit/producer-watermarks/legal-process-service")
interface AdminElevationAnchorClient {
    @GET
    fun head(): Response
}

/** Fail-closed audit-service adapter. Only a real 404 means no watermark has been committed. */
@ApplicationScoped
internal class AuditServiceAdminElevationAnchorReader(@RestClient private val client: AdminElevationAnchorClient) :
    AdminElevationAnchorReader {
    override fun head(): AdminElevationAnchor? = try {
        client.head().use { response ->
            if (response.status == Response.Status.NOT_FOUND.statusCode) return null
            check(response.status == Response.Status.OK.statusCode) {
                "audit-service watermark returned HTTP ${response.status}"
            }
            response.readEntity(AdminElevationAnchor::class.java)
        }
    } catch (missing: WebApplicationException) {
        if (missing.response?.status == Response.Status.NOT_FOUND.statusCode) {
            missing.response.close()
            null
        } else {
            throw missing
        }
    }
}

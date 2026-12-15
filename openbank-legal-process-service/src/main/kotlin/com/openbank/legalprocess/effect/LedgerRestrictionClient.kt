// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.util.UUID

/**
 * Ledger restriction fence enrolment (ADR-0397 D2). The bearer is minted ONLY by the named
 * oidc-client `ledger-restriction` (Keycloak client `openbank-legal-process`, ROLE_API only);
 * ledger_rest_ext.rego admits `ledger.restriction.apply` for that principal alone.
 */
@RegisterRestClient(configKey = "ledger-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("ledger-restriction")
@Path("/api/v1/ledger/restrictions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface LedgerRestrictionClient {
    @PUT
    @Path("/{restrictionId}")
    fun apply(@PathParam("restrictionId") restrictionId: UUID, body: JsonNode): LedgerProjectionResponse
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class LedgerProjectionResponse(
    val restrictionId: UUID? = null,
    val outcome: String? = null,
    val accountRevision: Long? = null,
)

// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.interest.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.time.OffsetDateTime
import java.util.UUID

internal const val PRODUCT_CATALOG_PATH = "/api/v2"
internal const val PRODUCT_CATALOG_EVENTS_PATH = "/events"

/**
 * Read-only v2 catalog boundary for the interest rate snapshotter.
 *
 * The change stream only contains durable identifiers. Every published revision is consequently
 * re-read by its immutable id and its offering is re-read to obtain the canonical specification id
 * that account-service puts on accounts. No interest accrual ever calls this client directly.
 */
@RegisterRestClient(configKey = "product-catalog")
@RegisterProvider(SyntheticTaintClientFilter::class)
@RegisterProvider(CatalogCursorResponseFilter::class)
// #8481: catalog reads are minted by the NAMED oidc-client `ledger` - Keycloak client
// `openbank-interest` holding the narrow catalog:read scope - never the shared `openbank-services`
// principal. account_rest_ext.rego grants service-account-openbank-interest catalog.read and nothing else there.
@OidcClientFilter("ledger")
@Produces(MediaType.APPLICATION_JSON)
@Path(PRODUCT_CATALOG_PATH)
interface ProductCatalogClient {
    @GET
    @Path(PRODUCT_CATALOG_EVENTS_PATH)
    fun events(
        @QueryParam("after") after: String?,
        @QueryParam("limit") @DefaultValue("1") limit: Int,
    ): Uni<CatalogEventPageClientResponse>

    @GET
    @Path("/revisions/{id}")
    fun revision(@PathParam("id") id: UUID): Uni<CatalogRevisionClientResponse>

    /**
     * The same revision as raw JSON, for the product-IR shadow (ADR-0352 phase 3): its `behaviour`
     * and `irSignature` are read by [com.openbank.interest.infrastructure.adapter.RestCatalogRevisionIrPort]
     * with a BigDecimal-preserving mapper, so a JSON number in the IR reaches the canonical hash exactly
     * as the catalog signed it. Never called on the posting path.
     */
    @GET
    @Path("/revisions/{id}")
    fun revisionJson(@PathParam("id") id: UUID): Uni<String>

    @GET
    @Path("/offerings/{id}")
    fun offering(@PathParam("id") id: UUID): Uni<CatalogOfferingClientResponse>
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogEventPageClientResponse(
    val items: List<CatalogEventClientResponse> = emptyList(),
    val nextCursor: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogEventClientResponse(
    val id: UUID,
    val aggregateType: String,
    val aggregateId: UUID,
    val eventType: String,
    val occurredAt: OffsetDateTime,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogRevisionClientResponse(
    val id: UUID,
    val offeringId: UUID,
    val schemaRef: CatalogSchemaRefClientResponse,
    val state: String,
    val content: CatalogRevisionContentClientResponse,
    val effectiveFrom: OffsetDateTime?,
    val effectiveTo: OffsetDateTime?,
    val contentHash: String?,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogSchemaRefClientResponse(val id: String, val version: Int)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogRevisionContentClientResponse(val attributes: JsonNode)

@JsonIgnoreProperties(ignoreUnknown = true)
data class CatalogOfferingClientResponse(val id: UUID, val specificationId: UUID)

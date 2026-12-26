// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.campaign.infrastructure.rest

import com.openbank.campaign.application.usecase.CampaignInteractionQuery
import com.openbank.campaign.domain.model.IncentiveOfferRef
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import jakarta.annotation.security.RolesAllowed
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.core.Response
import java.util.UUID

/**
 * Internal, data-minimising ownership check used by customer-edge before accepting an app event.
 *
 * The party comes from `CustomerContext`, not from the header's presence (#17843). A customer-acting
 * caller without the header is refused. A 404 covers every invalid case (unknown id, another party,
 * email, or a request that never made the notification handoff). Returning a common result prevents
 * the route becoming an oracle for campaign activity. The edge turns that 404 into its public
 * generic 400 response.
 */
@Path("/api/v1/campaigns/interactions")
@ApplicationScoped
class CampaignInteractionResource(private val query: CampaignInteractionQuery) {

    @Inject
    lateinit var customerContext: CustomerContextResolver

    @GET
    @Path("/{interactionRef}")
    @RolesAllowed("ROLE_API")
    @Authorize(action = "campaign.interaction.validate", resource = "#partyId")
    suspend fun validate(
        @PathParam("interactionRef") interactionRef: UUID,
        @HeaderParam(CustomerContext.HEADER) partyId: String?,
    ): Response {
        val party = customerContext.scope(parsePartyId(partyId)).customerPartyIdOrNull
            ?: return invalidInteractionResponse(partyId)
        if (!query.validate(interactionRef, party)) return invalidInteractionResponse(partyId)
        return Response.noContent().build()
    }

    @GET
    @Path("/{interactionRef}/attribution")
    @RolesAllowed("ROLE_API")
    @Authorize(action = "campaign.interaction.validate", resource = "#partyId")
    suspend fun attribution(
        @PathParam("interactionRef") interactionRef: UUID,
        @HeaderParam(CustomerContext.HEADER) partyId: String?,
    ): Response {
        val party = customerContext.scope(parsePartyId(partyId)).customerPartyIdOrNull
            ?: return invalidInteractionResponse(partyId)
        val attribution = query.resolveAttribution(interactionRef, party)
            ?: return invalidInteractionResponse(partyId)
        return Response.ok(
            CampaignInteractionAttributionResponse(
                campaignId = attribution.campaignId,
                stepOrder = attribution.stepOrder,
                channel = attribution.channel.name,
                incentiveOfferRef = attribution.incentiveOfferRef,
            ),
        ).build()
    }

    private fun parsePartyId(partyId: String?): UUID? = partyId?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    private fun invalidInteractionResponse(partyId: String?): Response =
        if (partyId?.let { runCatching { UUID.fromString(it) }.isSuccess } == true) {
            Response.status(Response.Status.NOT_FOUND).build()
        } else {
            Response.status(Response.Status.BAD_REQUEST).build()
        }
}

data class CampaignInteractionAttributionResponse(
    val campaignId: UUID,
    val stepOrder: Int,
    val channel: String,
    val incentiveOfferRef: IncentiveOfferRef?,
)

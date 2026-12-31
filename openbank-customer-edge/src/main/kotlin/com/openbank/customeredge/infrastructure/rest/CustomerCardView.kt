// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.ws.rs.core.Response

/**
 * A card as its holder, the account owner or a delegate sees it. Only the listed fields pass, so a
 * field added to the card service stays inside until it is listed here. Which reasons may be shown
 * is decided by [CustomerRestrictionView]; the time of a block is shown only together with its
 * reason. Not for `/cards/{id}/details`, which is a different document.
 */
internal object CustomerCardView {
    /**
     * Left out on purpose: `updatedAt`, which moves with every change the bank makes, and
     * `deliveryAddress`, which a delegate has no need for. The holder finds the address in the
     * data export.
     */
    private val FIELDS = setOf(
        "id", "partyId", "accountId", "productCode", "cardType", "network", "maskedPan",
        "cardholderName", "embossedName", "expiryDate", "status", "dailyLimitMinorUnits",
        "monthlyLimitMinorUnits", "currency", "activatedAt", "blockedAt", "blockedReason", "createdAt",
        "contactlessEnabled", "onlineEnabled", "atmEnabled", "abroadEnabled", "delegated",
        "delegationGrantId", "expiresAt", "closedReason",
    )

    /** Whose card and account it is; not said about a card that is only shared with the viewer. */
    private val OWNER_FIELDS = setOf("partyId", "accountId")

    /**
     * One card or a list of cards. A refusal carries no card and keeps its error body. With
     * [delegate] the viewer reaches the card through a grant only.
     */
    fun of(mapper: ObjectMapper, response: Response, delegate: Boolean = false): Response {
        val shown = CustomerRestrictionView.of(mapper, response)
        if (shown.statusInfo.family != Response.Status.Family.SUCCESSFUL) return shown
        val body = (shown.entity as? String)?.takeIf { it.isNotBlank() }
            ?: return Response.fromResponse(shown).entity("{}").build()
        val node = runCatching { mapper.readTree(body) }.getOrNull()
            ?: return Response.fromResponse(shown).entity("{}").build()
        val cards: JsonNode = if (node.isArray) {
            mapper.createArrayNode().addAll(node.filterIsInstance<ObjectNode>().map { project(it, delegate) })
        } else {
            (node as? ObjectNode)?.let { project(it, delegate) } ?: mapper.createObjectNode()
        }
        return Response.fromResponse(shown).entity(cards.toString()).build()
    }

    /** Projects [card] in place and returns it. */
    fun project(card: ObjectNode, delegate: Boolean = false): ObjectNode {
        CustomerRestrictionView.project(card)
        card.retain(if (delegate) FIELDS - OWNER_FIELDS else FIELDS)
        card.properties().filter { it.value.isContainerNode }.map { it.key }.forEach { card.remove(it) }
        if (!card.hasNonNull("blockedReason") && card.has("blockedAt")) card.putNull("blockedAt")
        return card
    }
}

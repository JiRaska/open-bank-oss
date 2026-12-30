// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import jakarta.ws.rs.core.Response

/**
 * How a customer is told about their verification: one overall state and what they have to do.
 *
 * The case is read only when the party record does not settle the state.
 */
internal object CustomerVerificationView {
    const val CONTACT_BANK = "CONTACT_BANK"
    const val NONE = "NONE"
    const val DOCUMENTS_REQUIRED = "DOCUMENTS_REQUIRED"
    const val UNDER_REVIEW = "UNDER_REVIEW"
    const val APPROVED = "APPROVED"

    const val EXPIRED = "EXPIRED"
    private const val ACTIVE = "ACTIVE"
    private const val SUSPENDED = "SUSPENDED"
    private const val IN_PROGRESS = "IN_PROGRESS"
    private const val NOT_STARTED = "NOT_STARTED"

    /** Nothing to verify. */
    private val ENDED = setOf("CLOSED", "MERGED")

    /** False when [party] alone decides the answer; the case is then not read at all. */
    fun needsCase(party: JsonNode): Boolean = party.text("status") !in ENDED + SUSPENDED + ACTIVE

    /** [party] and [case] are the upstream records; without both of them there is nothing to say. */
    fun of(mapper: ObjectMapper, party: JsonNode?, case: JsonNode?): ObjectNode {
        val partyStatus = party?.text("status")
        val status = status(partyStatus, case?.text("status"))
        return mapper.createObjectNode().apply {
            put("status", status)
            put("nextStep", nextStep(partyStatus) ?: caseStep(partyStatus, status))
            // Kept empty for clients that read the list.
            putArray("checks")
        }
    }

    private fun status(party: String?, case: String?): String = when {
        party == SUSPENDED -> UNDER_REVIEW
        party in ENDED -> NONE
        party == ACTIVE -> APPROVED
        party == null || case == null -> NONE
        case == EXPIRED || case == DOCUMENTS_REQUIRED -> case
        else -> UNDER_REVIEW
    }

    /** The step that follows from the party status; null when there is none. */
    fun nextStep(party: String?): String? = CONTACT_BANK.takeIf { party == SUSPENDED }

    private fun caseStep(party: String?, status: String): String = when {
        party in ENDED || status == APPROVED -> NONE
        status == DOCUMENTS_REQUIRED -> "PROVIDE_DOCUMENTS"
        status == UNDER_REVIEW -> "WAIT"
        else -> "START_VERIFICATION"
    }

    /** The party record as its owner sees it, with the same status and headers. */
    fun profile(mapper: ObjectMapper, response: Response): Response {
        if (response.statusInfo.family != Response.Status.Family.SUCCESSFUL) return response
        val body = (response.entity as? String)?.takeIf { it.isNotBlank() }
            ?: return Response.fromResponse(response).entity("{}").build()
        val party = runCatching { mapper.readTree(body) }.getOrNull() as? ObjectNode
            ?: return Response.fromResponse(response).entity("{}").build()
        party.retain(PROFILE_FIELDS)
        party.get("address")?.let {
            (it as? ObjectNode)?.let { address ->
                address.retain(ADDRESS_FIELDS)
                address.removeContainers()
            } ?: party.putNull("address")
        }
        party.removeContainers(except = "address")
        party.text("kycStatus")?.let { raw ->
            party.put("kycStatus", kycStatus(party.text("status"), raw))
        }
        nextStep(party.text("status"))?.let { party.put("nextStep", it) }
        return Response.fromResponse(response).entity(mapper.writeValueAsString(party)).build()
    }

    /**
     * The `kycStatus` of a party record as its owner is told it, on every route that shows one.
     * party-service applies the same mapping. Null when the record could not be read.
     */
    fun kycStatus(party: String?, kyc: String?): String? = when {
        party == null -> null
        party in ENDED -> NOT_STARTED
        party == ACTIVE -> APPROVED
        party != SUSPENDED && kyc == EXPIRED -> EXPIRED
        else -> IN_PROGRESS
    }

    /** Only the address may contain an object, and its own fields must be scalar. */
    private fun ObjectNode.removeContainers(except: String? = null) {
        properties().filter { it.key != except && it.value.isContainerNode }.map { it.key }.forEach { remove(it) }
    }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isTextual }?.asText()

    private val ADDRESS_FIELDS = setOf("line1", "line2", "city", "postalCode", "countryCode")

    /** The documented fields of the profile. */
    private val PROFILE_FIELDS = setOf(
        "id", "partyType", "status", "kycStatus", "legalName", "tradingName", "email", "phone",
        "registrationNumber", "registrationCountry", "legalForm", "address", "createdAt",
        "consentGdpr", "consentCapturedAt", "consentMarketing", "consentMarketingUpdatedAt", "mergedIntoPartyId",
    )
}

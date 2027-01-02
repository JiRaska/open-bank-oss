// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.approval.web.ApprovalEndpointSupport
import com.openbank.libs.approval.web.toApprovalResponse
import com.openbank.libs.audit.AuditChain
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.StaffIdentities
import com.openbank.party.application.port.`in`.PartyUseCase
import com.openbank.party.domain.model.PartyGdprExport
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.util.UUID

/** Why the complete record is needed. A closed list: free text could carry data about the person. */
enum class PartyFullExportPurpose {
    DATA_SUBJECT_REQUEST,
    SUPERVISORY_AUTHORITY_REQUEST,
    COMPLAINT_OR_DISPUTE,
    DATA_PROTECTION_REVIEW,
}

data class PartyFullExportRequest(val purpose: PartyFullExportPurpose?, val caseReference: String?)

/**
 * The complete record of a party, for the DPO and administrators. The subject's own export is
 * `GET /{id}/gdpr-export` on [PartyResource]; the customer channel is never admitted here.
 *
 * Every read needs a second person. The first call records a request and answers 202; a different
 * person decides it on [PartyFullExportApprovalResource]; the requester then repeats the call with
 * `X-Approval-Id`. The approval is created and consumed here rather than by the interceptor, so it
 * does not depend on `authz.four-eyes.enforce`. Both sides need a verified person in the token; without
 * one the call is refused rather than compared by account. The stored decision must name the checker's
 * person, different from the requester's, and a role allowed to decide; a decision without them is refused.
 */
@Path("/api/v1/parties")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Parties")
class PartyStaffExportResource {

    @Inject lateinit var partyUseCase: PartyUseCase

    @Inject lateinit var approvalStore: ApprovalStore

    @Inject lateinit var audit: PartyPiiRevealAudit

    @Inject lateinit var securityIdentity: SecurityIdentity

    @POST
    @Path("/{id}/gdpr-export/full")
    @Consumes(MediaType.APPLICATION_JSON)
    @RolesAllowed("ROLE_ADMIN", "ROLE_DPO")
    @Authorize(action = "party.gdprExport.full", resource = "#id")
    @Operation(summary = "The complete record of a party for authorised staff, after a second approval (ADR-0118)")
    suspend fun exportFullRecord(
        @PathParam("id") id: UUID,
        request: PartyFullExportRequest?,
        @HeaderParam("X-Approval-Id") approvalId: String?,
    ): Response {
        val staff = securityIdentity.requireInteractiveStaff()
        val purpose = requireNotNull(request?.purpose) { "A purpose is required" }
        val caseReference = requireNotNull(request?.caseReference?.takeIf(CASE_REFERENCE::matches)) {
            "A case reference such as DSR-1234 is required"
        }
        // The same spelling of the person that the approval endpoint uses for the checker.
        val maker = ApprovalEndpointSupport.checkerId(securityIdentity)
        val person = securityIdentity.requirePerson()
        val binding = binding(id, purpose, caseReference)
        if (approvalId == null) return requestApproval(id, maker, person, binding)

        val approval = approvalStore.find(approvalId)?.takeIf { it.permits(id, maker, person, binding) }
            ?: throw unusable()
        val export = partyUseCase.exportPartyData(id)
        // Consumed once, then recorded; a failure of either ends the call before any data leaves.
        approvalStore.markExecuted(approvalId) ?: throw unusable()
        audit.recordFullExport(
            PartyFullExportDisclosure(
                partyId = id,
                actorId = staff.subject,
                purpose = purpose,
                caseReference = caseReference,
                approvalId = approvalId,
                approvedBy = checkNotNull(approval.decidedBy),
            ),
        )
        return Response.ok(export.toResponse()).header("Cache-Control", "no-store").build()
    }

    private suspend fun requestApproval(
        id: UUID,
        maker: String,
        person: String,
        binding: ApprovalRequestBinding,
    ): Response {
        partyUseCase.getParty(id) // an unknown party is 404, not a request nobody can use
        val pending = approvalStore.createByPerson(
            action = ACTION,
            resourceId = id.toString(),
            makerId = maker,
            makerPersonId = person,
            binding = binding,
            makerActorKind = MakerActorKind.HUMAN,
        )
        return Response.accepted(pending.toApprovalResponse()).header("Cache-Control", "no-store").build()
    }

    companion object {
        const val ACTION = "party.gdprExport.full"

        /** Eight digits at most, so that a national identifier does not fit. */
        private val CASE_REFERENCE = Regex("[A-Z]{2,8}-[0-9]{1,8}")

        private fun unusable() =
            ClientErrorException("The approval does not cover this request", Response.Status.CONFLICT)

        private fun PendingApproval.permits(id: UUID, maker: String, person: String, binding: ApprovalRequestBinding) =
            action == ACTION &&
                status == ApprovalStatus.APPROVED &&
                resourceId == id.toString() &&
                makerId == maker &&
                makerPersonId == person &&
                requestFingerprint == binding.fingerprint &&
                isSecondPerson(decidedBy, maker) &&
                isOtherPerson(decidedByPersonId, person) &&
                decidedByRoles.any { it in PartyFullExportApprovalResource.DECIDING_ROLES }

        private fun isSecondPerson(checker: String?, maker: String) = checker != null &&
            checker != maker &&
            checker != "anonymous" &&
            !checker.startsWith(ServiceAccountIdentity.PRINCIPAL_PREFIX)

        private fun isOtherPerson(checkerPerson: String?, person: String) =
            !checkerPerson.isNullOrBlank() && checkerPerson != person

        // Joining is unambiguous: a UUID, an enum name and a matched reference never contain "|".
        private fun binding(id: UUID, purpose: PartyFullExportPurpose, caseReference: String) = ApprovalRequestBinding(
            fingerprint = AuditChain.sha256Hex("$ACTION|$id|$purpose|$caseReference"),
            summary = "Complete record of party $id. Purpose: $purpose. Case: $caseReference. " +
                "Refuse if the record is the requester's own or a close person's.",
        )
    }
}

/** A person in a staff session; a machine identity is refused whatever its roles. */
internal fun SecurityIdentity.requireInteractiveStaff(): JsonWebToken = (principal as? JsonWebToken)
    ?.takeIf { ServiceAccountIdentity.isInteractiveHumanToken(it) }
    ?: throw ForbiddenException("The complete record requires an interactive staff session")

/** The verified person behind the session, so that two accounts of one person never count as two people. */
internal fun SecurityIdentity.requirePerson(): String = StaffIdentities.personOf(this)
    ?: throw ForbiddenException("The complete record requires a token with a verified person")

private fun PartyGdprExport.toResponse() = mapOf(
    "subject" to mapOf(
        "id" to party.id,
        "partyType" to party.partyType,
        "classification" to party.classification,
        "status" to party.status,
        "legalName" to party.legalName,
        "tradingName" to party.tradingName,
        "dateOfBirth" to party.dateOfBirth,
        "nationality" to party.nationality,
        "taxId" to party.taxId,
        "registrationNumber" to party.registrationNumber,
        "registrationCountry" to party.registrationCountry,
        "legalForm" to party.legalForm,
        "email" to party.email,
        "phone" to party.phone,
        "discoverable" to party.discoverable,
        "address" to party.address,
        "kycStatus" to party.kycStatus,
        "amlStatus" to party.amlStatus,
        "mergedIntoPartyId" to party.mergedIntoPartyId,
        "createdAt" to party.createdAt,
        "updatedAt" to party.updatedAt,
        // Consent state is PII the subject agreed to/withheld — belongs in an Art 15 access
        // export same as everything else here. Gap pre-dates this PR (never wired in when
        // consentGdpr/consentMarketing were added) — closing it now since it's adjacent.
        "consentGdpr" to party.consentGdpr,
        "consentCapturedAt" to party.consentCapturedAt,
        "consentMarketing" to party.consentMarketing,
        "consentMarketingUpdatedAt" to party.consentMarketingUpdatedAt,
    ),
    "documents" to documents.map {
        mapOf(
            "documentType" to it.documentType,
            "documentNumber" to it.documentNumber,
            "issuingCountry" to it.issuingCountry,
            "expiryDate" to it.expiryDate,
            "verifiedAt" to it.verifiedAt,
            "createdAt" to it.createdAt,
        )
    },
    "declaration" to declaration,
    "kyc" to kyc.case,
    "cards" to cardData,
    "missingSections" to missingSections,
    "exportedAt" to exportedAt,
    "scope" to GDPR_EXPORT_SCOPE,
)

private const val GDPR_EXPORT_SCOPE =
    "party-service personal data, the declaration and identity-document metadata, the KYC case (kyc-service) and the " +
        "cards (card-issuance-service). For authorised staff; not to be handed to the subject."

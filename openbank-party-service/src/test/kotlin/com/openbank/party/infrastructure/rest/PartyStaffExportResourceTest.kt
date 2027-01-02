// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.rest

import com.openbank.libs.approval.ApprovalRequestBinding
import com.openbank.libs.approval.ApprovalStatus
import com.openbank.libs.approval.ApprovalStore
import com.openbank.libs.approval.MakerActorKind
import com.openbank.libs.approval.PendingApproval
import com.openbank.libs.authz.Authorize
import com.openbank.party.domain.model.KycSection
import com.openbank.party.domain.model.KycStatus
import com.openbank.party.domain.model.Party
import com.openbank.party.domain.model.PartyAmlProfile
import com.openbank.party.domain.model.PartyGdprExport
import com.openbank.party.domain.model.PartyStatus
import com.openbank.party.domain.model.PartyType
import com.openbank.party.domain.model.subjectView
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.ForbiddenException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

class PartyStaffExportResourceTest {

    private val partyId = UUID.fromString("00000000-0000-0000-0000-000000000001")
    private val at = Instant.parse("2026-12-01T10:00:00Z")
    private val party = Party(
        id = partyId,
        partyType = PartyType.INDIVIDUAL,
        status = PartyStatus.ACTIVE,
        legalName = "Jana Example",
        tradingName = null,
        dateOfBirth = null,
        nationality = null,
        taxId = null,
        registrationNumber = null,
        email = "jana@example.test",
        phone = null,
        address = null,
        kycStatus = KycStatus.APPROVED,
        createdAt = at,
        updatedAt = at,
    )
    private val request = PartyFullExportRequest(PartyFullExportPurpose.DATA_SUBJECT_REQUEST, "DSR-1234")
    private val binding = slot<ApprovalRequestBinding>()
    private val store = mockk<ApprovalStore> {
        coEvery {
            createByPerson(any(), any(), any(), any(), any(), capture(binding), any())
        } answers { approval(ApprovalStatus.PENDING, decidedBy = null) }
    }
    private val disclosures = mutableListOf<PartyFullExportDisclosure>()
    private val auditTrail = mockk<PartyPiiRevealAudit> {
        coEvery { recordFullExport(capture(disclosures)) } returns Unit
    }

    private fun approval(
        status: ApprovalStatus,
        decidedBy: String?,
        resourceId: UUID = partyId,
        makerPerson: String? = "EMP-1",
        checkerPerson: String? = "EMP-2",
        checkerRoles: Set<String> = setOf("ROLE_ADMIN"),
    ) = PendingApproval(
        id = APPROVAL,
        action = PartyStaffExportResource.ACTION,
        resourceId = resourceId.toString(),
        makerId = "dpo.maker",
        status = status,
        createdAt = OffsetDateTime.parse("2026-12-01T10:00:00Z"),
        decidedBy = decidedBy,
        requestFingerprint = binding.captured.fingerprint,
        summary = binding.captured.summary,
        makerActorKind = MakerActorKind.HUMAN,
        makerPersonId = makerPerson,
        decidedByPersonId = checkerPerson,
        decidedByRoles = checkerRoles,
    )

    private fun resource(
        username: String = "dpo.maker",
        client: String = "openbank-admin-ui",
        person: String? = "EMP-1",
    ) = PartyStaffExportResource().apply {
        partyUseCase = mockk {
            coEvery { getParty(partyId) } returns party
            coEvery { exportPartyData(partyId) } returns PartyGdprExport(party, emptyList(), at)
        }
        approvalStore = store
        audit = auditTrail
        securityIdentity = mockk {
            every { principal } returns mockk<JsonWebToken> {
                every { name } returns username
                every { subject } returns "staff-1"
                every { getClaim<Any?>(any<String>()) } returns null
                every { getClaim<Any?>("azp") } returns client
                every { getClaim<Any?>("person_id") } returns person
                every { getClaim<Any?>("preferred_username") } returns username
            }
        }
    }

    /** Asks for the approval as the maker, then makes the store hold [found] for the second call. */
    private suspend fun requested(found: () -> PendingApproval?): PartyStaffExportResource {
        val resource = resource()
        assertThat(resource.exportFullRecord(partyId, request, null).status).isEqualTo(202)
        coEvery { store.find(APPROVAL) } answers { found() }
        coEvery { store.markExecuted(APPROVAL) } answers { found() }
        return resource
    }

    private fun assertConflict(call: suspend () -> Any) {
        assertThatThrownBy { runBlocking { call() } }
            .isInstanceOfSatisfying(ClientErrorException::class.java) { assertThat(it.response.status).isEqualTo(409) }
    }

    private fun assertNothingLeft() {
        coVerify(exactly = 0) { store.markExecuted(any()) }
        assertThat(disclosures).isEmpty()
    }

    @Test
    fun `the first call returns no data and names the record for the second person`(): Unit = runBlocking {
        val resource = resource()

        val response = resource.exportFullRecord(partyId, request, null)

        assertThat(response.status).isEqualTo(202)
        assertThat(response.entity.toString()).doesNotContain("Jana", "jana@example.test")
        assertThat(binding.captured.summary).contains(partyId.toString(), "DATA_SUBJECT_REQUEST", "DSR-1234")
        coVerify(exactly = 0) { resource.partyUseCase.exportPartyData(any()) }
        assertNothingLeft()
    }

    @Test
    fun `the approval binding stays compatible with previously stored fingerprints`(): Unit = runBlocking {
        resource().exportFullRecord(partyId, request, null)
        assertThat(binding.captured.fingerprint).isEqualTo(
            "b6852ba113ced96a61ed1f90363d04c2448378cee8c5918bfd5a2208e2692793",
        )
    }

    @Test
    fun `an approved request returns the record after it was consumed and recorded`(): Unit = runBlocking {
        val resource = requested { approval(ApprovalStatus.APPROVED, "admin.checker") }

        val response = resource.exportFullRecord(partyId, request, APPROVAL)

        assertThat(response.status).isEqualTo(200)
        assertThat(response.getHeaderString("Cache-Control")).isEqualTo("no-store")
        assertThat(disclosures.single()).isEqualTo(
            PartyFullExportDisclosure(
                partyId = partyId,
                actorId = "staff-1",
                purpose = PartyFullExportPurpose.DATA_SUBJECT_REQUEST,
                caseReference = "DSR-1234",
                approvalId = APPROVAL,
                approvedBy = "admin.checker",
            ),
        )
        coVerifyOrder {
            store.markExecuted(APPROVAL)
            auditTrail.recordFullExport(any())
        }
    }

    @Test
    fun `the record carries the declaration and every field of the subject's own export`(): Unit = runBlocking {
        val resource = requested { approval(ApprovalStatus.APPROVED, "admin.checker") }
        val declared = mockk<PartyAmlProfile>()
        coEvery { resource.partyUseCase.exportPartyData(partyId) } returns PartyGdprExport(
            party.copy(registrationCountry = "CZ", legalForm = "101", discoverable = true),
            emptyList(),
            at,
            declaration = declared,
        )

        val record = resource.exportFullRecord(partyId, request, APPROVAL).entity as Map<*, *>

        assertThat(record["declaration"]).isSameAs(declared)
        val subject = record["subject"] as Map<*, *>
        assertThat(subject.keys).containsAll(party.subjectView().keys)
        assertThat(listOf(subject["registrationCountry"], subject["legalForm"], subject["discoverable"]))
            .containsExactly("CZ", "101", true)
    }

    @Test
    fun `the record says that the KYC case could not be read`(): Unit = runBlocking {
        val resource = requested { approval(ApprovalStatus.APPROVED, "admin.checker") }
        coEvery { resource.partyUseCase.exportPartyData(partyId) } returns
            PartyGdprExport(party, emptyList(), at, KycSection(case = null, readable = false))

        val record = resource.exportFullRecord(partyId, request, APPROVAL).entity as Map<*, *>

        assertThat(record["missingSections"]).isEqualTo(listOf("kyc"))
        assertThat(record["kyc"]).isNull()
    }

    @Test
    fun `nothing is returned when the audit record cannot be written`(): Unit = runBlocking {
        val resource = requested { approval(ApprovalStatus.APPROVED, "admin.checker") }
        coEvery { auditTrail.recordFullExport(any()) } throws IllegalStateException("broker unavailable")

        assertThatThrownBy { runBlocking { resource.exportFullRecord(partyId, request, APPROVAL) } }
            .hasMessageContaining("broker unavailable")
    }

    @Test
    fun `an approval that is open, refused, used, self-made, a machine's or for another party is not enough`(): Unit =
        runBlocking {
            val unusable = listOf<() -> PendingApproval?>(
                { null },
                { approval(ApprovalStatus.PENDING, null) },
                { approval(ApprovalStatus.REJECTED, "admin.checker") },
                { approval(ApprovalStatus.EXECUTED, "admin.checker") },
                { approval(ApprovalStatus.APPROVED, "dpo.maker") },
                { approval(ApprovalStatus.APPROVED, "service-account-openbank-services") },
                { approval(ApprovalStatus.APPROVED, "admin.checker", resourceId = UUID.randomUUID()) },
                { approval(ApprovalStatus.APPROVED, "admin.checker", makerPerson = null) },
                { approval(ApprovalStatus.APPROVED, "admin.checker", makerPerson = "EMP-2") },
            )
            unusable.forEach { found ->
                val resource = requested(found)
                assertConflict { resource.exportFullRecord(partyId, request, APPROVAL) }
                coVerify(exactly = 0) { resource.partyUseCase.exportPartyData(any()) }
            }
            assertNothingLeft()
        }

    @Test
    fun `a decision needs another verified person who held a role allowed to decide`(): Unit = runBlocking {
        val unusable = listOf<Pair<String?, Set<String>>>(
            null to setOf("ROLE_ADMIN"),
            " " to setOf("ROLE_ADMIN"),
            "EMP-1" to setOf("ROLE_ADMIN"),
            "EMP-2" to emptySet(),
            "EMP-2" to setOf("ROLE_OPERATOR"),
            null to emptySet(),
        )
        unusable.forEach { (person, roles) ->
            val resource = requested {
                approval(ApprovalStatus.APPROVED, "admin.checker", checkerPerson = person, checkerRoles = roles)
            }
            assertConflict { resource.exportFullRecord(partyId, request, APPROVAL) }
            coVerify(exactly = 0) { resource.partyUseCase.exportPartyData(any()) }
        }
        assertNothingLeft()

        PartyFullExportApprovalResource.DECIDING_ROLES.forEach { role ->
            val resource = requested {
                approval(ApprovalStatus.APPROVED, "admin.checker", checkerRoles = setOf("ROLE_OPERATOR", role))
            }
            assertThat(resource.exportFullRecord(partyId, request, APPROVAL).status).isEqualTo(200)
        }
    }

    @Test
    fun `an approval does not cover another purpose, another case or another requester`(): Unit = runBlocking {
        val resource = requested { approval(ApprovalStatus.APPROVED, "admin.checker") }
        val otherCase = request.copy(caseReference = "DSR-9999")
        val otherPurpose = request.copy(purpose = PartyFullExportPurpose.COMPLAINT_OR_DISPUTE)

        assertConflict { resource.exportFullRecord(partyId, otherCase, APPROVAL) }
        assertConflict { resource.exportFullRecord(partyId, otherPurpose, APPROVAL) }
        assertConflict { resource("dpo.other").exportFullRecord(partyId, request, APPROVAL) }
        assertNothingLeft()
    }

    @Test
    fun `a purpose and a well-formed case reference are required`() {
        val invalid = listOf(
            null,
            request.copy(purpose = null),
            request.copy(caseReference = null),
            request.copy(caseReference = "about Jana"),
            request.copy(caseReference = "ID-1234567890"),
        )
        invalid.forEach { body ->
            assertThatThrownBy { runBlocking { resource().exportFullRecord(partyId, body, null) } }
                .isInstanceOf(IllegalArgumentException::class.java)
        }
        coVerify(exactly = 0) { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a token without a verified person is refused, for the request and for the read`(): Unit = runBlocking {
        requested { approval(ApprovalStatus.APPROVED, "admin.checker") }
        listOf(null, APPROVAL).forEach { id ->
            assertThatThrownBy { runBlocking { resource(person = null).exportFullRecord(partyId, request, id) } }
                .isInstanceOf(ForbiddenException::class.java)
        }
        coVerify(exactly = 1) { store.createByPerson(any(), any(), any(), any(), any(), any(), any()) }
        assertNothingLeft()
    }

    @Test
    fun `the request records the verified person who made it`(): Unit = runBlocking {
        resource().exportFullRecord(partyId, request, null)
        coVerify { store.createByPerson(any(), partyId.toString(), "dpo.maker", "EMP-1", any(), any(), any()) }
    }

    @Test
    fun `a machine identity is refused whatever its roles`() {
        val machine = resource("service-account-openbank-services", "openbank-services")
        assertThatThrownBy { runBlocking { machine.exportFullRecord(partyId, request, null) } }
            .isInstanceOf(ForbiddenException::class.java)
    }

    @Test
    fun `only administrators and the DPO are admitted`() {
        val method = PartyStaffExportResource::class.java.declaredMethods.single { it.name == "exportFullRecord" }
        assertThat(method.getAnnotation(RolesAllowed::class.java).value)
            .containsExactlyInAnyOrder("ROLE_ADMIN", "ROLE_DPO")
        assertThat(method.getAnnotation(Authorize::class.java).action).isEqualTo("party.gdprExport.full")
    }

    private companion object {
        const val APPROVAL = "approval-1"
    }
}

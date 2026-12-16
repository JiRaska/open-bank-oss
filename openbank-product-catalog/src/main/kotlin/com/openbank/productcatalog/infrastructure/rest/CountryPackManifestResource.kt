// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governed.ArtifactSignature
import com.openbank.libs.market.CountryPackCompatibility
import com.openbank.libs.market.CountryPackEnvelope
import com.openbank.libs.market.CountryPackEvidence
import com.openbank.libs.market.CountryPackManifest
import com.openbank.libs.market.CountryPackOwner
import com.openbank.libs.market.CountryPackSource
import com.openbank.libs.market.MarketCountry
import com.openbank.libs.market.MarketKey
import com.openbank.libs.market.PackReference
import com.openbank.libs.market.PassportMode
import com.openbank.libs.security.StaffIdentities
import com.openbank.productcatalog.application.CatalogConflictException
import com.openbank.productcatalog.application.CatalogForbiddenException
import com.openbank.productcatalog.application.CatalogNotFoundException
import com.openbank.productcatalog.infrastructure.persistence.CountryPackManifestRepository
import com.openbank.productcatalog.infrastructure.security.CatalogRoles
import com.openbank.productcatalog.infrastructure.security.CatalogScopeRoleMapper
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.jwt.JsonWebToken
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@Path("/api/v2/country-pack-manifests")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
class CountryPackManifestResource(
    private val repository: CountryPackManifestRepository,
    private val identity: SecurityIdentity,
    private val scopeMapper: CatalogScopeRoleMapper,
    @ConfigProperty(name = "openbank.catalog.security.scope-claim", defaultValue = "scope")
    private val scopeClaim: String,
) {
    @POST
    @RolesAllowed(CatalogRoles.AUTHOR)
    @Authorize(action = "catalog.author")
    suspend fun propose(request: CountryPackManifestRequest): Response {
        val maker = requireStaff(CatalogRoles.AUTHOR)
        val manifest = request.manifest()
        val id = Ids.newId()
        if (!repository.insert(id, manifest, maker)) {
            throw CatalogConflictException("country-pack manifest digest is already proposed")
        }
        return Response.status(Response.Status.CREATED)
            .entity(CountryPackManifestCreated(id, manifest.digest()))
            .build()
    }

    @POST
    @Path("/{manifestId}/approve")
    @RolesAllowed(CatalogRoles.PUBLISH)
    @Authorize(action = "catalog.publish", resource = "#manifestId")
    suspend fun approve(@PathParam("manifestId") manifestId: UUID, request: CountryPackApprovalRequest): Response {
        val checker = requireStaff(CatalogRoles.PUBLISH)
        val approved = repository.approve(manifestId, request.digest, checker)
        if (!approved) throw CatalogConflictException("country-pack manifest cannot be approved")
        return Response.noContent().build()
    }

    @GET
    @Path("/{manifestId}")
    @RolesAllowed(CatalogRoles.READ, CatalogRoles.AUTHOR, CatalogRoles.PUBLISH)
    @Authorize(action = "catalog.read", resource = "#manifestId")
    suspend fun get(@PathParam("manifestId") manifestId: UUID): CountryPackManifestView {
        val row = repository.get(manifestId) ?: throw CatalogNotFoundException("country-pack manifest not found")
        return CountryPackManifestView(manifestId, row.digest, row.snapshot, row.approved)
    }

    private fun requireStaff(role: String): UUID {
        val token = identity.principal as? JsonWebToken
        val staff = StaffIdentities.from(token)
        val person = staff.person
        val allowed = token != null &&
            token.getClaim<String>("azp") == "openbank-admin-ui" &&
            "ROLE_API" !in identity.roles &&
            staff.strongAuth &&
            person != null &&
            role in scopeMapper.roles(token.getClaim<Any?>(scopeClaim), identity.roles)
        if (!allowed) throw CatalogForbiddenException("staff identity, catalogue authority and MFA are required")
        return UUID.nameUUIDFromBytes("passport-staff:${requireNotNull(person)}".toByteArray(Charsets.UTF_8))
    }
}

data class CountryPackManifestRequest(
    val bankId: UUID,
    val establishmentId: UUID,
    val hostCountry: String,
    val mode: String,
    val offeringId: UUID,
    val channel: String,
    val customerSegment: String,
    val packs: List<PackReference?>,
    val content: Map<String, Any?>,
    val envelope: CountryPackEnvelopeRequest,
    val signature: ArtifactSignature?,
) {
    fun manifest() = CountryPackManifest(
        MarketKey(
            bankId,
            establishmentId,
            MarketCountry(hostCountry),
            PassportMode.valueOf(mode),
            offeringId,
            channel,
            customerSegment,
        ),
        packs.mapIndexed { index, pack -> requireNotNull(pack) { "packs[$index] must not be null" } },
        content,
        envelope.domain(),
        signature,
    )
}

data class CountryPackEnvelopeRequest(
    val schemaVersion: String,
    val version: Int,
    val effectiveFrom: Instant,
    val effectiveUntil: Instant?,
    val sources: List<CountryPackSourceRequest?>,
    val owners: List<CountryPackOwnerRequest?>,
    val requiredControls: List<String?>,
    val compatibility: CountryPackCompatibilityRequest,
    val evidence: List<CountryPackEvidenceRequest?>,
) {
    fun domain() = CountryPackEnvelope(
        schemaVersion,
        version,
        effectiveFrom,
        effectiveUntil,
        sources.mapIndexed { index, source ->
            val present = requireNotNull(source) { "envelope.sources[$index] must not be null" }
            CountryPackSource(present.reference, present.reviewedOn, present.applicableFrom, present.applicableUntil)
        },
        owners.mapIndexed { index, owner ->
            val present = requireNotNull(owner) { "envelope.owners[$index] must not be null" }
            CountryPackOwner(present.ownerId, present.role)
        },
        requiredControls.mapIndexed { index, control ->
            requireNotNull(control) { "envelope.requiredControls[$index] must not be null" }
        },
        CountryPackCompatibility(compatibility.minSchemaVersion, compatibility.maxSchemaVersion),
        evidence.mapIndexed { index, item ->
            val present = requireNotNull(item) { "envelope.evidence[$index] must not be null" }
            CountryPackEvidence(present.requirement, present.evidenceRef)
        },
    )
}

data class CountryPackSourceRequest(
    val reference: String,
    val reviewedOn: LocalDate,
    val applicableFrom: LocalDate,
    val applicableUntil: LocalDate?,
)

data class CountryPackOwnerRequest(val ownerId: String, val role: String)
data class CountryPackCompatibilityRequest(val minSchemaVersion: String, val maxSchemaVersion: String)
data class CountryPackEvidenceRequest(val requirement: String, val evidenceRef: String)

data class CountryPackApprovalRequest(val digest: String) {
    init {
        require(digest.matches(Regex("^[a-f0-9]{64}$"))) { "digest must be a lowercase SHA-256 digest" }
    }
}

data class CountryPackManifestCreated(val manifestId: UUID, val digest: String)
data class CountryPackManifestView(
    val manifestId: UUID,
    val digest: String,
    val snapshot: String,
    val approved: Boolean,
)

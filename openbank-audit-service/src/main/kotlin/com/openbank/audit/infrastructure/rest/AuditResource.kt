// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.audit.infrastructure.rest

import com.openbank.audit.application.AuditAnchorService
import com.openbank.audit.domain.model.EntryHashStatus
import com.openbank.audit.domain.model.EvidenceBundle
import com.openbank.audit.domain.model.EvidenceEntry
import com.openbank.audit.infrastructure.persistence.AuditRepository
import com.openbank.libs.authz.Authorize
import com.openbank.libs.security.Roles
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.media.Schema
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.time.Instant
import java.util.UUID

@Path("/api/v1/audit")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Audit")
class AuditResource {

    @Inject lateinit var repo: AuditRepository

    @Inject lateinit var anchors: AuditAnchorService

    companion object {
        /** Upper bound on a customer-facing page; mirrors the access-log cap. */
        private const val MAX_CUSTOMER_PAGE = 500

        private val operationJson = com.fasterxml.jackson.databind.ObjectMapper()
    }

    @GET
    @Path("/customer/{partyId}")
    // Customer-facing privacy view (P2-27): the customer edge proxies a caller's OWN access
    // trail here, injecting partyId from the JWT so a client-supplied id never reaches this
    // path. Roles mirror the edge-proxied precedent (document-service SignatureCeremonyResource)
    // because they have to: UpstreamClient authenticates as the `openbank-edge` client, whose
    // service account carries ROLE_OPERATOR — @RolesAllowed(ROLE_API) alone 403'd every call
    // before OPA was ever consulted. ROLE_OPERATOR is also held by real staff, so the narrowing
    // is OPA's job: `audit.customerRead` is a DISTINCT action from the auditor-facing
    // `audit.trail.inspect`, granted by rest.rego's `edge-service-audit-customer` rule to exactly the
    // `service-account-openbank-edge` principal id and nothing else. The payload is deliberately
    // not projected: the app gets event metadata, not event internals.
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "audit.customerRead", resource = "#partyId")
    @Operation(summary = "Get a party's own access log (customer privacy view)")
    suspend fun getCustomerAccessLog(
        @PathParam("partyId") partyId: String,
        @QueryParam("limit") @DefaultValue("100") limit: Int,
    ): Response {
        val entries = repo.findByAggregateId(partyId, limit.coerceIn(1, 500)).map {
            mapOf(
                "eventType" to it.eventType,
                "aggregateType" to it.aggregateType,
                "actorType" to it.actorType,
                "sourceService" to it.sourceService,
                "occurredAt" to it.occurredAt.toString(),
            )
        }
        return Response.ok(entries).build()
    }

    /**
     * "What did they do with my account" — the grantor transparency query (ADR-0232 D5, #2990
     * AC10). Every action a delegate took ON BEHALF OF [grantorPartyId], newest first.
     *
     * Same edge-proxy gate and the same `audit.customerRead` OPA action as the customer access
     * log above, for the same reason and with the same contract: the edge injects the party from
     * the JWT so a client-supplied id never reaches this path, and `rest.rego` grants the action
     * to exactly `service-account-openbank-edge`. Reusing that action rather than minting one
     * keeps a policy-bundle restamp off a change that does not need it — the cost is that any
     * principal already able to read a party's own access log can read this too. Those are the
     * same principal set today; if they ever diverge this needs its own action.
     *
     * Projected, not raw: the grantor is entitled to know *that* their delegate paid, when, and
     * under which grant — not to the full event payload, which is regulated evidence for the
     * auditor-gated routes below. `actorId` (the delegate) is included because withholding it
     * would defeat the point of the view.
     */
    @GET
    @Path("/on-behalf-of/{grantorPartyId}")
    @RolesAllowed(Roles.API, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "audit.customerRead", resource = "#grantorPartyId")
    @Operation(
        summary = "Actions taken on behalf of a grantor by their delegates (ADR-0232 D5)",
        description = "The data behind \"what did they do with my account\": every audited action " +
            "whose on-behalf-of party is this grantor. Optionally narrowed to one delegate " +
            "(?delegatePartyId=) or one grant (?delegationId=).",
    )
    suspend fun getDelegatedActionsForGrantor(
        @PathParam("grantorPartyId") grantorPartyId: String,
        @QueryParam("delegatePartyId") delegatePartyId: String?,
        @QueryParam("delegationId") delegationId: String?,
        @QueryParam("limit") @DefaultValue("100") limit: Int,
    ): Response {
        val entries = repo.findOnBehalfOf(
            grantorPartyId = grantorPartyId,
            delegatePartyId = delegatePartyId?.takeIf { it.isNotBlank() },
            delegationId = delegationId?.takeIf { it.isNotBlank() },
            limit = limit.coerceIn(1, MAX_CUSTOMER_PAGE),
        ).map {
            mapOf(
                "entryId" to it.id.toString(),
                "eventType" to it.eventType,
                "operation" to extractOperation(it.payload),
                "delegatePartyId" to it.actorId,
                "delegationId" to it.delegationId,
                "resourceType" to it.aggregateType,
                "sourceService" to it.sourceService,
                "occurredAt" to it.occurredAt.toString(),
            )
        }
        return Response.ok(entries).build()
    }

    /**
     * The customer-facing verb ("payments.domestic"), read out of the chain-hashed payload rather
     * than stored beside it. A second copy of a field that already exists in the payload is a
     * field that can disagree with it; this projection reads the evidence.
     */
    private fun extractOperation(payload: String): String? =
        runCatching { operationJson.readTree(payload)["operation"]?.asText() }.getOrNull()

    @GET
    @Path("/entries/{aggregateId}")
    // The audit trail is regulated evidence (SOX/DORA): read-only and role-gated.
    // AUDITOR is the dedicated read-only audit role; ADMIN and COMPLIANCE also need it
    // for investigations. Never @PermitAll — an unauthenticated audit log is itself an
    // audit finding (K7). The action is deliberately NOT a `*.read`: base rest.rego's
    // operator-read-any / compliance-read-any grant every `.read` to any HUMAN-classified
    // ROLE_OPERATOR / ROLE_COMPLIANCE holder, Keycloak service accounts included. The verb
    // `inspect` is outside that set, so only audit_rest_ext.rego's oversight rule (which
    // excludes `service-account-*`) can permit it.
    @RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")
    @Authorize(action = "audit.trail.inspect", resource = "#aggregateId")
    @Operation(summary = "Get audit trail for an aggregate (account, party, transaction, etc.)")
    suspend fun getAuditTrail(
        @PathParam("aggregateId") aggregateId: String,
        @QueryParam("limit") @DefaultValue("100") limit: Int,
    ): Response = Response.ok(repo.findByAggregateId(aggregateId, limit.coerceIn(1, 500))).build()

    /**
     * ADR-0214 D3 evidence bundle: everything the chain holds about one aggregate (a loan
     * application, a loan), oldest first, each entry with its own hash recomputed at read time.
     *
     * The ONE audit route ROLE_CREDIT_RISK may read (#11900): lending's
     * `GET /applications/{id}/evidence` forwards the signed-in person's own token here, so the
     * human stays the principal end to end and no service account is ever granted the trail.
     * The OPA rule refuses `service-account-*` identities for that reason.
     */
    @GET
    @Path("/evidence/{aggregateId}")
    @RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE", "ROLE_CREDIT_RISK")
    @Authorize(action = "audit.evidence.reconstruct", resource = "#aggregateId")
    @Operation(summary = "Ordered, hash-checked evidence bundle for one aggregate (ADR-0214 D3)")
    suspend fun getEvidence(@PathParam("aggregateId") aggregateId: String): Response =
        Response.ok(EvidenceResponse.of(repo.evidenceFor(aggregateId))).build()

    @GET
    @Path("/entries/by-actor/{actorId}")
    // Same regulated-evidence gate as the aggregate trail above; JAX-RS prefers this literal
    // "by-actor" segment over the {aggregateId} template, so the two routes never collide.
    @RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")
    @Authorize(action = "audit.trail.inspect", resource = "#actorId")
    @Operation(
        summary = "Get audit entries for one actor across all ingress channels (ADR-0226) — " +
            "the forensic 'what did person X do' query, optionally narrowed by ?channel=ui|mcp|api",
    )
    suspend fun getActorTrail(
        @PathParam("actorId") actorId: String,
        @QueryParam("channel") channel: String?,
        @QueryParam("limit") @DefaultValue("100") limit: Int,
    ): Response = Response.ok(repo.findByActorId(actorId, channel, limit.coerceIn(1, 500))).build()

    /**
     * Re-walk the hash chain and report whether it is intact (ADR-0086 / DORA Art. 17).
     *
     * The chain is computed over all `audit_entries` rows ordered by insertion sequence.
     * Any in-place edit, deletion, or re-ordering of rows produces a recomputation
     * mismatch at the first affected row, reported as `chainStatus: "BROKEN"` plus the
     * `firstBrokenAt` entry id.
     *
     * When [fromEventId] is supplied the walk starts at that entry (inclusive) using its
     * own `prevHash` as the anchor, so incident responders can verify a specific tail of
     * the log without re-walking the entire history.
     *
     * Response:
     * ```json
     * {
     *   "chainStatus": "INTACT" | "BROKEN",
     *   "checkedCount": 1234,
     *   "unchainedCount": 0,
     *   "firstBrokenAt": null | "<uuid>"
     * }
     * ```
     */
    @GET
    @Path("/integrity")
    @RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")
    @Authorize(action = "audit.verify", resource = "")
    @Operation(
        summary = "Verify the audit hash chain (ADR-0086)",
        description = "Recomputes every SHA-256 link end-to-end. Returns BROKEN and the first " +
            "broken entry id if any row was edited, deleted or re-ordered. Supply fromEventId " +
            "to verify only the tail of the chain from a known-good anchor.",
    )
    suspend fun verifyIntegrity(
        @Parameter(
            description = "Start the integrity walk at this entry_id (inclusive). " +
                "Omit to walk the full chain from the genesis block.",
            schema = Schema(implementation = UUID::class),
        )
        @QueryParam("fromEventId") fromEventId: String?,
    ): Response {
        val anchor = fromEventId?.let {
            runCatching { UUID.fromString(it.trim()) }.getOrNull()
                ?: return Response.status(400)
                    .entity("""{"error":"fromEventId must be a valid UUID"}""")
                    .type(MediaType.APPLICATION_JSON)
                    .build()
        }
        val result = repo.verifyChain(anchor)
        val body = IntegrityResponse(
            chainStatus = if (result.intact) "INTACT" else "BROKEN",
            checkedCount = result.checked,
            unchainedCount = result.unchained,
            firstBrokenAt = result.firstBrokenEntryId,
        )
        return Response.ok(body).build()
    }

    /**
     * List recent signed anchors (ADR-0031 D5). Each anchor is an externally-signed checkpoint
     * over the chain head at a point in time.
     */
    @GET
    @Path("/anchors")
    @RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")
    @Authorize(action = "audit.anchors.export", resource = "")
    @Operation(summary = "List recent signed audit anchors (ADR-0031 D5)")
    suspend fun listAnchors(@QueryParam("limit") @DefaultValue("50") limit: Int): Response =
        Response.ok(anchors.recent(limit)).build()

    /**
     * Return the KMS public key for a specified recorded anchor generation. This stays under the
     * same auditor gate as the anchors themselves.
     */
    @GET
    @Path("/anchors/verification-key")
    @RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")
    @Authorize(action = "audit.verify", resource = "")
    @Operation(summary = "Get the public key for offline audit-anchor verification (ADR-0031 D5)")
    suspend fun anchorVerificationKey(@QueryParam("keyId") keyId: String?): Response =
        anchors.verificationKey(requireNotNull(keyId) { "keyId is required" })?.let { Response.ok(it).build() }
            ?: Response.status(Response.Status.NOT_FOUND)
                .entity("""{"error":"no public verification key exists for this recorded anchor key"}""")
                .type(MediaType.APPLICATION_JSON)
                .build()

    /**
     * Verify every signed anchor: recompute each digest, check its signature, and confirm the
     * attested chain head still matches the live chain. Detects a wholesale rewrite of the log
     * that the internal hash-chain walk in [verifyIntegrity] alone cannot (ADR-0031 D5).
     */
    @GET
    @Path("/anchors/verify")
    @RolesAllowed("ROLE_AUDITOR", "ROLE_ADMIN", "ROLE_COMPLIANCE")
    @Authorize(action = "audit.verify", resource = "")
    @Operation(
        summary = "Verify all signed audit anchors (ADR-0031 D5)",
        description = "Recomputes each anchor digest, verifies its signature, and confirms the " +
            "attested head hash still matches the live chain. Returns BROKEN with the first " +
            "failing anchor if a signature is invalid or the chain was rewritten.",
    )
    suspend fun verifyAnchors(): Response = Response.ok(anchors.verifyAnchors()).build()
}

/**
 * Wire-format for `GET /api/v1/audit/integrity` (ADR-0086).
 *
 * Fields:
 * - chainStatus: "INTACT" when every recomputed link matches; "BROKEN" on the first mismatch.
 * - checkedCount: number of chained rows verified (rows without record_hash excluded).
 * - unchainedCount: rows written before the hash-chain migration (V5) — counted, not verifiable.
 * - firstBrokenAt: entry_id of the first broken link; null when chainStatus is INTACT.
 */
data class IntegrityResponse(
    val chainStatus: String,
    val checkedCount: Long,
    val unchainedCount: Long,
    val firstBrokenAt: UUID?,
)

/**
 * Wire shape of [com.openbank.audit.domain.model.EvidenceBundle]. `attestation` names what backs
 * the bundle (`audit-chain`, as opposed to lending's former `local-outbox`); `tampered` is true if
 * any entry's hash failed to recompute; `fullChainVerification` points at the walk that also
 * proves nothing was deleted or re-ordered, which per-entry recomputation cannot.
 */
data class EvidenceResponse(
    val aggregateId: String,
    val attestation: String,
    val entryCount: Int,
    val truncated: Boolean,
    val tampered: Boolean,
    val hashStatusCounts: Map<EntryHashStatus, Int>,
    val fullChainVerification: String,
    val entries: List<EvidenceEntryView>,
) {
    companion object {
        fun of(bundle: EvidenceBundle) = EvidenceResponse(
            aggregateId = bundle.aggregateId,
            attestation = "audit-chain",
            entryCount = bundle.entries.size,
            truncated = bundle.truncated,
            tampered = bundle.tampered,
            hashStatusCounts = EntryHashStatus.entries.associateWith { s ->
                bundle.entries.count { it.hashStatus == s }
            },
            fullChainVerification = "/api/v1/audit/integrity",
            entries = bundle.entries.map(EvidenceEntryView::of),
        )
    }
}

data class EvidenceEntryView(
    val entryId: UUID,
    val eventType: String,
    val aggregateType: String,
    val sourceService: String,
    val actorId: String?,
    val actorType: String?,
    val correlationId: String?,
    val occurredAt: Instant,
    val occurredAtSource: String,
    val recordedAt: Instant,
    val payload: String,
    val recordHash: String?,
    val prevHash: String?,
    val hashStatus: EntryHashStatus,
) {
    companion object {
        fun of(e: EvidenceEntry) = EvidenceEntryView(
            entryId = e.entry.id,
            eventType = e.entry.eventType,
            aggregateType = e.entry.aggregateType,
            sourceService = e.entry.sourceService,
            actorId = e.entry.actorId,
            actorType = e.entry.actorType,
            correlationId = e.entry.correlationId,
            occurredAt = e.entry.occurredAt,
            occurredAtSource = e.entry.occurredAtSource.name,
            recordedAt = e.entry.recordedAt,
            payload = e.entry.payload,
            recordHash = e.recordHash,
            prevHash = e.prevHash,
            hashStatus = e.hashStatus,
        )
    }
}

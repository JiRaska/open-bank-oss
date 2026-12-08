// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.infrastructure.persistence.repository.McpConnectionActivityStore
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import io.quarkus.security.identity.SecurityIdentity
import jakarta.annotation.security.RolesAllowed
import jakarta.inject.Inject
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * #16650 — mcp-service's batched report of customer-channel tool calls, feeding the connection
 * activity the customer sees in the app. Internal: never routed from the edge.
 *
 * Same two independent identity checks as `/mcp-client/resolve`: OPA admits only mcp-service's own
 * service-account (`delegation_rest_ext.rego`, reason `mcp-connection-activity-record`, keyed on the
 * principal ID — never on a principal type), and this handler refuses every other verified client in
 * code so an advisory PDP does not widen it. A request carrying the edge's customer-party header is
 * refused: this is not a customer route.
 *
 * What is accepted is only what is stored: the registered tool NAME, the capability, an outcome
 * enum and a timestamp, plus the (party, client, connection|grant) locator that the store resolves
 * against its own rows. A record that matches no connection of that party and client is dropped,
 * not an error — mcp-service fires and forgets, and must never retry into a hot loop.
 */
@Path("/api/v1/delegations/mcp-client/activity")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
class McpConnectionActivityIngestResource(
    private val store: McpConnectionActivityStore,
    meters: io.micrometer.core.instrument.MeterRegistry,
) {
    /** Bounded: one series per reason class, no party, client or connection label. */
    private val rejected = meters.counter(REJECTED_METRIC, "reason", "malformed")
    private val stale = meters.counter(REJECTED_METRIC, "reason", "stale")

    @Inject
    lateinit var identity: SecurityIdentity

    @POST
    @RolesAllowed("ROLE_API")
    @McpTransportOnly
    @Authorize(action = "delegation.mcp-client.activity.record")
    suspend fun record(
        request: RecordActivityRequest?,
        @HeaderParam(DelegationResource.CUSTOMER_PARTY_HEADER) customerPartyId: UUID?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
    ): RecordActivityResponse {
        if (customerPartyId != null || !ServiceAccountIdentity.isClient(identity, setOf(MCP_SERVICE_CLIENT))) {
            throw ForbiddenException("MCP connection activity is reported by mcp-service only")
        }
        val batchKey = requireNotNull(idempotencyKey?.let { runCatching { UUID.fromString(it) }.getOrNull() }) {
            "Idempotency-Key header (a UUID) is required"
        }
        val entries = requireNotNull(request?.entries) { "entries is required" }
        require(entries.size in 1..MAX_BATCH) { "entries must hold 1..$MAX_BATCH records" }
        val now = Instant.now()
        // Per record, not per batch: one malformed line from a newer mcp-service must not throw
        // away the valid ones beside it. A bad record is dropped and counted, never stored.
        val valid = entries.mapNotNull { entry ->
            runCatching { entry.validated() }.getOrNull().also { if (it == null) rejected.increment() }
        }
        val records = valid.filter { Duration.between(it.occurredAt, now) <= MAX_AGE }
        stale.increment((valid.size - records.size).toDouble())
        return RecordActivityResponse(
            received = entries.size,
            stored = store.record(batchKey, records),
            rejected = entries.size - valid.size,
        )
    }

    data class RecordActivityRequest(val entries: List<ActivityRecord>? = null)

    data class ActivityRecord(
        val partyId: UUID? = null,
        val clientId: String? = null,
        val connectionId: UUID? = null,
        val grantId: UUID? = null,
        val tool: String? = null,
        val capability: String? = null,
        val outcome: String? = null,
        val occurredAt: Instant? = null,
    ) {
        fun validated(): McpConnectionActivityStore.Record {
            val party = requireNotNull(partyId) { "partyId is required" }
            val client = requireNotNull(clientId?.takeIf(CLIENT_ID::matches)) { "clientId is malformed" }
            require(connectionId != null || grantId != null) { "connectionId or grantId is required" }
            val name = requireNotNull(tool?.takeIf(TOOL::matches)) { "tool is malformed" }
            val cap = requireNotNull(capability?.takeIf(CAPABILITY::matches)) { "capability is malformed" }
            val result = requireNotNull(
                McpConnectionActivityStore.Outcome.entries.firstOrNull { it.name == outcome },
            ) { "outcome is not one of ${McpConnectionActivityStore.Outcome.entries}" }
            val at = requireNotNull(occurredAt) { "occurredAt is required" }
            return McpConnectionActivityStore.Record(party, client, connectionId, grantId, name, cap, result, at)
        }
    }

    data class RecordActivityResponse(val received: Int, val stored: Int, val rejected: Int = 0)

    private companion object {
        const val MCP_SERVICE_CLIENT = "openbank-mcp"
        const val REJECTED_METRIC = "openbank.delegation.mcp.activity.rejected"
        const val MAX_BATCH = 100

        /** A record older than this is stale telemetry, dropped rather than back-dated into the view. */
        val MAX_AGE: Duration = Duration.ofHours(1)
        val CLIENT_ID = Regex("^[a-z0-9][a-z0-9-]{0,63}$")
        val TOOL = Regex("^[a-z][a-z0-9_]{0,63}$")
        val CAPABILITY = Regex("^[A-Z][A-Z0-9_]{0,63}$")
    }
}

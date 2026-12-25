// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.client

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.jboss.resteasy.reactive.RestResponse
import java.math.BigDecimal
import java.util.UUID

/**
 * Typed client for the ledger-service journal API (ADR-0028 D3). The lending book never mutates
 * balances itself: it hands the ledger a balanced double-entry journal and the ledger is the single
 * system of record for money movements. Mirrors the contract the transaction-service already uses
 * (`POST /api/v1/journals`), which is the platform's only ledger ingestion surface.
 *
 * A service bearer token is injected by the named oidc-client `m2m`; the call is guarded by
 * [LedgerCallGuard] (retry/timeout/circuit-breaker).
 */
@RegisterRestClient(configKey = "ledger-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
// #10486: this client's bearer is minted by the NAMED oidc-client `m2m` - Keycloak client
// `openbank-lending` (ROLE_API only) - never the shared `openbank-services` default client.
@OidcClientFilter("m2m")
@Path("/api/v1/journals")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface LedgerRestClient {

    @POST
    fun postJournal(request: PostJournalRequest): Uni<JournalResponse>

    /** Same call, keeping the response headers: `Idempotent-Replayed` says whether it booked (#10904). */
    @POST
    fun postJournalWithHeaders(request: PostJournalRequest): Uni<RestResponse<JournalResponse>>
}

data class PostJournalRequest(
    val idempotencyKey: String,
    val transactionId: UUID,
    val entryDate: String,
    val valueDate: String,
    val description: String?,
    val lines: List<JournalLineRequest>,
    val createdBy: UUID,
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val branchBookId: UUID? = null,
)

data class JournalLineRequest(
    val glAccountId: UUID,
    val side: String,
    val amount: BigDecimal,
    val currencyCode: String,
    val fxRate: BigDecimal?,
    val baseAmount: BigDecimal,
    val baseCurrencyCode: String,
)

data class JournalResponse(
    val id: UUID,
    val transactionId: UUID,
    val status: String,
    // Already present in the ledger's JournalEntryResponse/OpenAPI; absent older replies are unproven.
    val entryDate: String? = null,
    val branchBookId: UUID? = null,
    /** The lines of the stored journal; after a replay these are the first request's, not this one's. */
    val lines: List<JournalLineResponse>? = null,
)

/**
 * Read only to compare amounts. Every caller parses it after the journal is booked, so a missing field or an
 * [amount] that is not a number must not fail the parsing. The ledger sends the amount as a JSON number, which
 * Jackson turns into its text unchanged.
 */
data class JournalLineResponse(val side: String? = null, val amount: String? = null, val currencyCode: String? = null)

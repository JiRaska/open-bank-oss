// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.libs.synthetic.SyntheticTaint
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.math.BigDecimal
import java.util.UUID

@RegisterRestClient(configKey = "ledger-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
// #10486: this client's bearer is minted by the NAMED oidc-client `m2m` - Keycloak client
// `openbank-transaction` (ROLE_API only) - never the shared `openbank-services` default client.
@OidcClientFilter("m2m")
@Path("/api/v1/journals")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface LedgerRestClient {

    @POST
    @Path("/branch-payments")
    fun postBranchPayment(
        request: BranchPaymentRequest,
        @HeaderParam(SyntheticTaint.KAFKA_HEADER) taint: String?,
    ): Uni<BranchPaymentReceipt>

    @POST
    @Path("/branch-payments/synthetic")
    fun postSyntheticBranchPayment(
        request: BranchPaymentRequest,
        @HeaderParam(SyntheticTaint.KAFKA_HEADER) taint: String,
    ): Uni<BranchPaymentReceipt>

    @POST
    fun postJournal(request: PostJournalRequest): Uni<JournalResponse>

    @POST
    @Path("/synthetic")
    fun postSyntheticJournal(
        request: PostJournalRequest,
        @HeaderParam(SyntheticTaint.KAFKA_HEADER) taint: String,
    ): Uni<JournalResponse>

    /** ADR-0392 record-only verification: read ONE journal entry (ledger.read). */
    @GET
    @Path("/{journalId}")
    fun getJournal(@PathParam("journalId") journalId: UUID): Uni<JournalEntryView>

    /** Every journal booked for a transaction; an empty list, not a 404, when there is none. */
    @GET
    @Path("/transaction/{transactionId}")
    fun getJournalsOf(@PathParam("transactionId") transactionId: UUID): Uni<List<JournalResponse>>

    @POST
    @Path("/booked")
    fun postBookedJournal(
        request: BookedJournalRequest,
        @HeaderParam("Idempotency-Key") idempotencyKey: String,
        @HeaderParam(SyntheticTaint.KAFKA_HEADER) taint: String?,
    ): Uni<JournalResponse>

    @POST
    @Path("/{journalId}/reverse")
    fun reverseJournal(@PathParam("journalId") journalId: UUID, request: ReverseJournalRequest): Uni<JournalResponse>
}

data class BookedJournalRequest(
    val journal: PostJournalRequest,
    val booking: JournalBookingInput,
    val synthetic: Boolean,
)

data class JournalBookingInput(
    val contextVersionId: UUID,
    val legalEntityId: UUID,
    val operatingMode: String,
    val establishmentId: UUID?,
)

data class PostJournalRequest(
    val idempotencyKey: String,
    val transactionId: UUID,
    val entryDate: String,
    val valueDate: String,
    val description: String?,
    val lines: List<JournalLineRequest>,
    val createdBy: UUID,
)

data class JournalLineRequest(
    val glAccountId: UUID,
    val side: String,
    val amount: BigDecimal,
    val currencyCode: String,
    val fxRate: BigDecimal?,
    val baseAmount: BigDecimal,
    val baseCurrencyCode: String,
    // Sub-ledger dimension (ADR-0039 Phase B): the customer account whose deposit-control pocket
    // this leg belongs to. Set only on deposit-control legs; null on cash-clearing / FX-position
    // legs. Nullable + default keeps the ledger contract backward-compatible.
    val subAccountId: UUID? = null,
)

data class ReverseJournalRequest(val reason: String, val reversedBy: UUID)

data class JournalResponse(val id: UUID, val transactionId: UUID, val status: String)

/** Subset of ledger's JournalEntryResponse the record-only check reads; unknown fields are ignored. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class JournalEntryView(
    val id: UUID,
    val transactionId: UUID,
    val status: String,
    val entryDate: String,
    val valueDate: String,
    val lines: List<JournalLineView> = emptyList(),
    val origin: JournalOriginView? = null,
    val synthetic: Boolean? = null,
)

/** ADR-0392: ledger API 1.36.0 `origin`; `submitter` is the authenticated poster. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class JournalOriginView(val kind: String? = null, val submitter: String? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class JournalLineView(
    val subAccountId: UUID? = null,
    val side: String,
    val amount: BigDecimal,
    val currencyCode: String,
)

data class BranchPaymentRequest(
    val idempotencyKey: String,
    val transactionId: UUID,
    val bankId: UUID,
    val sourceAccountId: UUID?,
    val targetAccountId: UUID?,
    val sourceBookId: UUID?,
    val targetBookId: UUID?,
    val amount: BigDecimal,
    val currency: String,
    val entryDate: java.time.LocalDate,
    val valueDate: java.time.LocalDate,
    val createdBy: UUID,
)
data class BranchPaymentReceipt(val transactionId: UUID, val bankId: UUID, val journalIds: List<UUID?>)

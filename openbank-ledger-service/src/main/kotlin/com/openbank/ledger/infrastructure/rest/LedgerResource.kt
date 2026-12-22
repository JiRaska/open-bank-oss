// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonInclude
import com.openbank.ledger.application.port.`in`.GetAccountCurrencyBalanceQuery
import com.openbank.ledger.application.port.`in`.GetJournalQuery
import com.openbank.ledger.application.port.`in`.GetJournalsByTransactionQuery
import com.openbank.ledger.application.port.`in`.GetSubLedgerBalancesQuery
import com.openbank.ledger.application.port.`in`.GetTrialBalanceQuery
import com.openbank.ledger.application.port.`in`.JournalLineRequest
import com.openbank.ledger.application.port.`in`.LedgerUseCase
import com.openbank.ledger.application.port.`in`.ListJournalsQuery
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.application.port.`in`.ReplayBookedChangesCommand
import com.openbank.ledger.application.port.`in`.ReplayBookedChangesResult
import com.openbank.ledger.application.port.`in`.ReplayBookedChangesUseCase
import com.openbank.ledger.application.port.`in`.ReverseJournalCommand
import com.openbank.ledger.application.port.out.FactoringPostingIntent
import com.openbank.ledger.application.usecase.AccountingClassService
import com.openbank.ledger.domain.model.AccountCurrencyBalance
import com.openbank.ledger.domain.model.JournalBookingAttribution
import com.openbank.ledger.domain.model.JournalBookingMode
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalLine
import com.openbank.ledger.domain.model.JournalOrigin
import com.openbank.ledger.domain.model.JournalSide
import com.openbank.ledger.domain.model.LedgerScope
import com.openbank.ledger.domain.model.SubLedgerBalance
import com.openbank.ledger.domain.model.TrialBalance
import com.openbank.ledger.domain.model.YearEndResultAllocationPlan
import com.openbank.ledger.infrastructure.security.BranchJournalBooks
import com.openbank.ledger.infrastructure.security.FactoringJournalBindings
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import com.openbank.libs.web.SYNTHETIC_TAINT_PROPERTY
import com.openbank.libs.web.SyntheticTaintContext
import com.openbank.libs.web.SyntheticTaintRelay
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DefaultValue
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.jwt.JsonWebToken
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.math.BigDecimal
import java.net.URI
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Access control (K7 / ADR-0018): the general ledger is the bank's book of record, so **no endpoint
 * may be `@PermitAll`/unauthenticated**. Reads (journals, trial balance) were previously `@PermitAll`
 * — a money-path disclosure exposure — now gated to service callers (balance reconciliation reads the
 * ledger, ADR-0039), auditors (SOX/DORA evidence), viewers, operators and admin. Posting/reversing a
 * journal stays operator-only. Roles come from [Roles] (not raw strings). Enforced by Quarkus OIDC and
 * locked by LedgerSecurityContractTest.
 */
@Path("/api/v1/journals")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Ledger", description = "General ledger journal entries")
@Suppress("TooManyFunctions") // Both journal posting routes share validation and authorization in this resource.
class LedgerResource(
    private val clock: Clock,
    private val ledgerUseCase: LedgerUseCase,
    private val replayUseCase: ReplayBookedChangesUseCase,
    private val accountingClasses: AccountingClassService,
) {

    @jakarta.inject.Inject
    private lateinit var callerIdentity: io.quarkus.security.identity.SecurityIdentity

    @jakarta.inject.Inject
    private lateinit var branchBooks: BranchJournalBooks

    @jakarta.inject.Inject
    private lateinit var factoringBindings: FactoringJournalBindings

    /**
     * Request-scoped taint decision, written by [com.openbank.libs.web.SyntheticTaintRequestFilter]
     * on the CDI request context so a suspended resource method still sees it after the coroutine
     * dispatch (#14058). The raw `ContainerRequestContext` property is kept only as a fallback read.
     */
    @jakarta.inject.Inject
    private lateinit var taintContext: SyntheticTaintContext

    @jakarta.inject.Inject
    private lateinit var syntheticTransferJournalScope: SyntheticTransferJournalScope

    @GET
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "ledger.list", resource = "")
    @Operation(summary = "List journal entries")
    suspend fun listJournals(
        @QueryParam("fromDate") @DefaultValue("2020-01-01") fromDate: String,
        @QueryParam("toDate") toDate: String?,
        @QueryParam("limit") @DefaultValue("20") limit: Int,
        @QueryParam("cursor") cursor: String?,
    ): Response {
        val to = toDate?.let { LocalDate.parse(it) } ?: LocalDate.now(clock)
        val from = LocalDate.parse(fromDate)
        val page = ledgerUseCase.listJournals(ListJournalsQuery(from, to, limit, cursor))
        return Response.ok(page.toResponse()).build()
    }

    @GET
    @Path("/trial-balance")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "ledger.read", resource = "")
    @Operation(
        summary = "Trial balance — debit/credit totals per GL account (must net to zero)",
        description = "scope selects the population (ADR-0252): REAL_ONLY (default), " +
            "SYNTHETIC_ONLY or ALL. Omitting it excludes bank-owned canary activity, which is the " +
            "answer a regulatory reader needs; the response echoes the scope it counted.",
    )
    suspend fun trialBalance(
        @QueryParam("asOf") asOf: String?,
        // Nullable, not @DefaultValue: absent means REAL_ONLY, which LedgerScope.parse owns
        // alongside the rejection of an unrecognised value (a typo must not silently answer real).
        @QueryParam("scope") scope: String?,
    ): Response {
        val date = asOf?.let { LocalDate.parse(it) } ?: LocalDate.now(clock)
        val trialBalance = ledgerUseCase.getTrialBalance(GetTrialBalanceQuery(date, LedgerScope.parse(scope)))
        return Response.ok(trialBalance.toResponse()).build()
    }

    @GET
    @Path("/accounts/{code}/balance")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "ledger.read", resource = "")
    @Operation(
        summary = "A GL account's balance in one transaction currency (native amounts, #11107)",
        description = "Sums the native amount of booked lines in `currency` up to and including " +
            "`asOf`; base-only CZK lines (FX revaluation) never move a foreign-currency balance.",
    )
    suspend fun accountCurrencyBalance(
        @PathParam("code") code: String,
        @QueryParam("asOf") asOf: String?,
        @QueryParam("currency") currency: String?,
        @QueryParam("scope") scope: String?,
    ): Response {
        requireNotNull(asOf) { "query parameter 'asOf' is required" }
        requireNotNull(currency) { "query parameter 'currency' is required" }
        require(CURRENCY_CODE.matches(currency)) { "query parameter 'currency' must be an ISO 4217 code" }
        val date = try {
            LocalDate.parse(asOf)
        } catch (e: java.time.format.DateTimeParseException) {
            throw IllegalArgumentException("query parameter 'asOf' must be YYYY-MM-DD", e)
        }
        val ledgerScope = LedgerScope.parse(scope)
        val balance = ledgerUseCase.getAccountCurrencyBalance(
            GetAccountCurrencyBalanceQuery(code, currency, date, ledgerScope),
        )
        return Response.ok(balance.toResponse(ledgerScope.name)).build()
    }

    @GET
    @Path("/sub-ledger-balances")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "ledger.read", resource = "")
    @Operation(summary = "Per-customer deposit-control sub-ledger balances (ADR-0039 Phase B)")
    suspend fun subLedgerBalances(
        @QueryParam("asOf") asOf: String?,
        @QueryParam("subAccountId") subAccountId: UUID?,
    ): Response {
        val date = asOf?.let { LocalDate.parse(it) } ?: LocalDate.now(clock)
        val balances = ledgerUseCase.getSubLedgerBalances(GetSubLedgerBalancesQuery(date, subAccountId))
        val result = SubLedgerBalancesResponse(
            asOf = date.toString(),
            balances = balances.map { it.toResponse() },
        )
        return Response.ok(result).build()
    }

    @GET
    @Path("/{journalId}")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "ledger.read", resource = "#journalId")
    @Operation(summary = "Get journal entry by ID")
    suspend fun getJournal(@PathParam("journalId") journalId: UUID): Response {
        val entry = ledgerUseCase.getJournal(GetJournalQuery(journalId))
        return Response.ok(entry.toResponse()).build()
    }

    @GET
    @Path("/transaction/{transactionId}")
    @RolesAllowed(Roles.API, Roles.AUDITOR, Roles.VIEWER, Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "ledger.read", resource = "#transactionId")
    @Operation(summary = "Get journal entries by transaction ID")
    suspend fun getJournalsByTransaction(@PathParam("transactionId") transactionId: UUID): Response {
        val entries = ledgerUseCase.getJournalsByTransaction(GetJournalsByTransactionQuery(transactionId))
        return Response.ok(entries.map { it.toResponse() }).build()
    }

    @POST
    // ROLE_API admits per-service M2M identities (#10486: interest-service's own client
    // `openbank-interest` holds ROLE_API only). RBAC is the coarse gate; WHICH ROLE_API holder may
    // post is decided by identity in ledger_rest_ext.rego, and any other ROLE_API principal is
    // denied there (ledger_rest_ext_test.rego: test_other_role_api_service_account_may_not_create).
    @RolesAllowed(Roles.API, Roles.OPERATOR)
    @Authorize(action = "ledger.create", resource = "")
    @Operation(summary = "Post a balanced journal entry")
    suspend fun postJournal(
        // Nullable on purpose: JAX-RS injects null for an absent body, and a `suspend fun` emits no
        // `Intrinsics.checkNotNullParameter`, so a non-nullable declaration would let that null flow
        // into the body and NPE at the first dereference -- a 500 for what is a malformed request.
        request: PostJournalRequest?,
        @Context
        requestContext: ContainerRequestContext,
    ): Response = bookJournal(request, isSynthetic(requestContext))

    @POST
    @Path("/synthetic")
    @SyntheticTaintRelay("openbank-transaction", enabledProperty = "openbank.synthetic-transfer.relay-enabled")
    @RolesAllowed(Roles.API, Roles.OPERATOR)
    @Authorize(action = "ledger.create", resource = "")
    @Operation(summary = "Post a journal that requires an authenticated synthetic origin")
    suspend fun postSyntheticJournal(
        request: PostJournalRequest?,
        @Context requestContext: ContainerRequestContext,
    ): Response {
        if (!isSynthetic(requestContext)) throw ForbiddenException("Synthetic journal requires a trusted origin")
        syntheticTransferJournalScope.requireRelayedJournal(callerIdentity, request)
        return bookJournal(request, synthetic = true)
    }

    @POST
    @Path("/factoring")
    @RolesAllowed(Roles.API)
    @Authorize(action = "ledger.create", resource = "")
    @Operation(summary = "Post a journal through the dedicated Factoring intent")
    suspend fun postFactoringJournal(
        request: PostJournalRequest?,
        @Context requestContext: ContainerRequestContext,
    ): Response {
        if (!ServiceAccountIdentity.isPrincipal(callerIdentity, FactoringPostingIntent.PRINCIPAL)) {
            throw ForbiddenException("Factoring journal intent requires the verified Factoring client")
        }
        if (!isSynthetic(
                requestContext,
            )
        ) {
            throw ForbiddenException("Factoring journal requires a trusted synthetic origin")
        }
        return bookJournal(request, synthetic = true, factoringPosting = true)
    }

    @POST
    @Path("/booked")
    @SyntheticTaintRelay("openbank-transaction", enabledProperty = "openbank.synthetic-transfer.relay-enabled")
    @RolesAllowed(Roles.API)
    @Authorize(action = "ledger.create", resource = "")
    @Operation(summary = "Post an attributed journal from the transaction workload")
    suspend fun postBookedJournal(
        request: BookedJournalRequest?,
        @HeaderParam("Idempotency-Key") idempotencyKey: String?,
        @Context requestContext: ContainerRequestContext,
    ): Response {
        requireTransactionWorkload()
        requireNotNull(request) { "a booked journal body is required" }
        requireNotNull(idempotencyKey) { "Idempotency-Key header is required" }
        require(idempotencyKey.isNotBlank() && idempotencyKey == request.journal.idempotencyKey) {
            "Idempotency-Key must match the journal idempotency key"
        }
        val synthetic = isSynthetic(requestContext)
        val suppliedOrigin = requireNotNull(request.synthetic) { "synthetic is required" }
        if (suppliedOrigin != synthetic) throw ForbiddenException("Journal origin does not match the trusted origin")
        if (synthetic) syntheticTransferJournalScope.requireRelayedJournal(callerIdentity, request.journal)
        return bookJournal(request.journal, synthetic, request.booking.toDomain())
    }

    private fun requireTransactionWorkload() {
        val token = callerIdentity.principal as? JsonWebToken ?: throw ForbiddenException()
        val trusted = token.getClaim<String>("azp") == "openbank-transaction" &&
            token.getClaim<String>("preferred_username") == "service-account-openbank-transaction"
        if (!trusted) {
            throw ForbiddenException()
        }
    }

    // Both values carry the filter's authenticated trust decision. Either true value wins.
    private fun isSynthetic(requestContext: ContainerRequestContext): Boolean =
        taintContext.tainted || requestContext.getProperty(SYNTHETIC_TAINT_PROPERTY) == true

    private suspend fun bookJournal(
        request: PostJournalRequest?,
        synthetic: Boolean,
        bookingAttribution: JournalBookingAttribution? = null,
        factoringPosting: Boolean = false,
    ): Response {
        if (ServiceAccountIdentity.verifiedPrincipalName(callerIdentity) ==
            com.openbank.ledger.application.usecase.BillingFeePostingService.BILLING_PRINCIPAL
        ) {
            throw jakarta.ws.rs.ForbiddenException("Use the dedicated billing fee action")
        }
        requireNotNull(request) { "a request body is required" }
        // ADR-0096 D3: this prefix is reserved for the year-end closing journal, whose attribution
        // is written only by the allocation's own transaction. A generic post under it would be an
        // unattributed closing journal that blocks the year's attestation.
        require(!request.idempotencyKey.startsWith(YearEndResultAllocationPlan.KEY_PREFIX)) {
            "idempotency keys starting with '${YearEndResultAllocationPlan.KEY_PREFIX}' are reserved"
        }
        val factoringOrigin = if (factoringPosting) verifyFactoringOrigin(request) else null
        factoringBindings.requireAllowed(callerIdentity, synthetic) {
            request.requireLines().map { it.side to it.subAccountId }
        }
        request.branchBookId?.let { branchBooks.requireDisbursementBook(it, callerIdentity, request.idempotencyKey) }
        val command = PostJournalCommand(
            idempotencyKey = request.idempotencyKey,
            transactionId = request.transactionId,
            entryDate = LocalDate.parse(request.entryDate),
            valueDate = LocalDate.parse(request.valueDate),
            description = request.description,
            lines = request.requireLines().map { it.toCommand(accountingClasses) },
            postedBy = request.createdBy,
            synthetic = synthetic,
            bookingAttribution = bookingAttribution,
            branchBookId = request.branchBookId,
            origin = factoringOrigin ?: request.origin?.let { origin ->
                check(!callerIdentity.isAnonymous) { "authenticated journal submitter is required" }
                origin.toDomain(callerIdentity.principal.name)
            },
            factoringPosting = factoringPosting,
        )
        val outcome = ledgerUseCase.postJournalWithOutcome(command)
        val entry = outcome.entry
        return Response.created(URI.create("/api/v1/journals/${entry.id}"))
            .entity(entry.toResponse())
            .type(MediaType.APPLICATION_JSON)
            // #10904: a replayed idempotency key answers with the same 201 and the same body as the
            // original posting. This header is the only thing telling the caller nothing was posted.
            .header(IDEMPOTENT_REPLAYED_HEADER, outcome.replayed.toString())
            .build()
    }

    private fun verifyFactoringOrigin(request: PostJournalRequest): JournalOrigin {
        if (!FactoringPostingIntent.isReserved(request.idempotencyKey)) {
            throw ForbiddenException("Factoring journal intent requires a factoring key")
        }
        require(FactoringPostingIntent.validKeyLength(request.idempotencyKey)) {
            "Factoring journal key exceeds its reserved length or has no operation identifier"
        }
        val expected = FactoringPostingIntent.origin(request.transactionId)
        val supplied = request.origin?.toDomain(FactoringPostingIntent.PRINCIPAL)
        if (supplied != null && supplied != expected) {
            throw ForbiddenException("Factoring journal origin does not match its transaction identity")
        }
        return expected
    }

    @POST
    @Path("/{journalId}/reverse")
    // #10486 batch 2: ROLE_API admitted so transaction-service's own identity (ROLE_API only) reaches
    // OPA; ledger_rest_ext.rego grants ledger.reverse to service-account-openbank-transaction ALONE
    // and denies every other ROLE_API holder (test_other_role_api_sa_may_not_reverse_or_create).
    @RolesAllowed(Roles.API, Roles.OPERATOR)
    @Authorize(action = "ledger.reverse", resource = "#journalId")
    @Operation(summary = "Reverse a posted journal entry")
    suspend fun reverseJournal(@PathParam("journalId") journalId: UUID, request: ReverseJournalRequest): Response {
        val cmd = ReverseJournalCommand(journalId = journalId, reason = request.reason, reversedBy = request.reversedBy)
        val entry = ledgerUseCase.reverseJournal(cmd)
        return Response.ok(entry.toResponse()).build()
    }

    @POST
    @Path("/replay-booked-changes")
    @RolesAllowed(Roles.OPERATOR, Roles.ADMIN)
    @Authorize(action = "ledger.replay", resource = "")
    @Operation(
        summary = "Re-emit historical AccountBookedChanged events for a date window (ops recovery, #860)",
        description = "Reconstructs and re-enqueues the ledger's own already-posted booked movements so a " +
            "downstream projection that missed them can catch up idempotently. Posts no journal and mutates " +
            "no ledger state. dryRun (default true) previews the counts + net delta per currency without emitting.",
    )
    suspend fun replayBookedChanges(request: ReplayBookedChangesRequest): Response {
        val result = replayUseCase.replay(
            ReplayBookedChangesCommand(
                from = LocalDate.parse(request.from),
                to = LocalDate.parse(request.to),
                dryRun = request.dryRun,
            ),
        )
        return Response.ok(result.toResponse()).build()
    }
}

/**
 * A leg names its GL account in exactly one of two ways: `glAccountId` (the chart, as before) or
 * `accountingClass` + `accountingRole` (ADR-0341 D3), which the ledger resolves through its own
 * accountingClass -> GL map using the leg's `currencyCode`. A product service that posts by class
 * carries no literal account; both or neither is a 400.
 */
data class PostJournalLineRequest(
    val glAccountId: UUID? = null,
    val accountingClass: String? = null,
    val accountingRole: String? = null,
    val side: String,
    val amount: BigDecimal,
    val currencyCode: String,
    val fxRate: BigDecimal? = null,
    val baseAmount: BigDecimal,
    val baseCurrencyCode: String,
    val subAccountId: UUID? = null,
) {
    suspend fun toCommand(classes: AccountingClassService) = JournalLineRequest(
        glAccountId = resolveGlAccount(classes),
        side = JournalSide.valueOf(side),
        amount = amount,
        currencyCode = currencyCode,
        fxRate = fxRate,
        baseAmount = baseAmount,
        baseCurrencyCode = baseCurrencyCode,
        subAccountId = subAccountId,
    )

    private suspend fun resolveGlAccount(classes: AccountingClassService): UUID {
        val byClass = accountingClass != null || accountingRole != null
        require(glAccountId == null || !byClass) {
            "a journal line names its account by glAccountId OR by accountingClass+accountingRole, not both"
        }
        if (glAccountId != null) return glAccountId
        require(accountingClass != null && accountingRole != null) {
            "a journal line needs glAccountId, or both accountingClass and accountingRole"
        }
        return classes.resolve(accountingClass, accountingRole, currencyCode).glAccountId
    }
}

data class BookedJournalRequest(
    val journal: PostJournalRequest,
    val booking: JournalBookingInput,
    val synthetic: Boolean?,
)

data class JournalBookingInput(
    val contextVersionId: UUID,
    val legalEntityId: UUID,
    val operatingMode: JournalBookingMode,
    val establishmentId: UUID? = null,
) {
    fun toDomain() = JournalBookingAttribution(legalEntityId, contextVersionId, operatingMode, establishmentId)
}

data class PostJournalRequest(
    val idempotencyKey: String,
    val transactionId: UUID,
    val entryDate: String,
    val valueDate: String,
    val description: String? = null,
    val createdBy: UUID,
    /**
     * Declared with a NULLABLE element type on purpose, because that is the truth on the wire.
     *
     * Jackson's Kotlin module null-checks CONSTRUCTOR PARAMETERS; it does not check the ELEMENTS of
     * a collection. So `"lines": [null]` deserialises happily into a `List<PostJournalLineRequest>`
     * holding a null, and Kotlin's non-null element type is a compile-time promise nothing keeps.
     * Writing the type honestly is what makes [requireLines] reachable instead of dead code.
     */
    val lines: List<PostJournalLineRequest?>,
    val origin: JournalOriginInput? = null,
    val branchBookId: UUID? = null,
) {
    /**
     * The lines, with every element proven present.
     *
     * `IllegalArgumentException` is mapped to 400 by libs-runtime's `CommonExceptionMappers`, so no
     * service-local mapper is needed or wanted (two mappers for one type are selected at random per
     * request, #526).
     */
    fun requireLines(): List<PostJournalLineRequest> = lines.mapIndexed { index, line ->
        requireNotNull(line) { "lines[$index] must not be null" }
    }
}

data class ReverseJournalRequest(val reason: String, val reversedBy: UUID)

data class JournalLineResponse(
    val id: UUID,
    val glAccountId: UUID,
    val side: String,
    val amount: java.math.BigDecimal,
    val currencyCode: String,
    val baseAmount: java.math.BigDecimal,
    val baseCurrencyCode: String,
    val sequence: Int,
    val subAccountId: UUID? = null,
)

data class JournalEntryResponse(
    val id: UUID,
    val entryNumber: Long?,
    val transactionId: UUID,
    val entryDate: String,
    val valueDate: String,
    val description: String?,
    val status: String,
    val lines: List<JournalLineResponse>,
    val createdAt: String,
    /** ADR-0252: posted by a bank-owned canary, so excluded from the regulatory aggregates. */
    val synthetic: Boolean,
    /**
     * ADR-0392: who posted this journal. `submitter` is the authenticated principal the ledger
     * stamped at posting time (never a wire value); absent when the poster sent no origin.
     * NON_NULL: a body without it is byte-identical to before, so no consumer pact moves.
     */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val origin: JournalOriginResponse? = null,
    val branchBookId: UUID? = null,
)

data class JournalOriginResponse(val kind: String, val submitter: String)

private fun JournalLine.toResponse() = JournalLineResponse(
    id = id,
    glAccountId = glAccountId,
    side = side.name,
    amount = amount.amount,
    currencyCode = amount.currency.code,
    baseAmount = baseAmount.amount,
    baseCurrencyCode = baseAmount.currency.code,
    sequence = sequence,
    subAccountId = subAccountId,
)

internal fun JournalEntry.toResponse() = JournalEntryResponse(
    id = id,
    entryNumber = entryNumber,
    transactionId = transactionId,
    entryDate = entryDate.toString(),
    valueDate = valueDate.toString(),
    description = description,
    status = status.name,
    lines = lines.map { it.toResponse() },
    createdAt = createdAt.toString(),
    synthetic = synthetic,
    origin = origin?.let { JournalOriginResponse(kind = it.kind.name, submitter = it.authenticatedSubmitter) },
    branchBookId = branchBookId,
)

private fun CursorPage<JournalEntry>.toResponse() =
    CursorPage(data = data.map { it.toResponse() }, pagination = pagination)

data class TrialBalanceLineResponse(
    val glAccountId: UUID,
    val code: String,
    val name: String,
    val type: String,
    val currency: String,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
    val net: BigDecimal,
)

data class TrialBalanceResponse(
    val asOf: String,
    /** Which population these totals were computed over (ADR-0252); REAL_ONLY unless asked. */
    val scope: String,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
    val balanced: Boolean,
    val lines: List<TrialBalanceLineResponse>,
)

data class SubLedgerBalanceResponse(
    val subAccountId: UUID,
    val currency: String,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
    val net: BigDecimal,
)

data class AccountCurrencyBalanceResponse(
    val code: String,
    val currency: String,
    val asOf: String,
    val scope: String,
    val debit: BigDecimal,
    val credit: BigDecimal,
    val net: BigDecimal,
)

private val CURRENCY_CODE = Regex("^[A-Z]{3}$")

private fun AccountCurrencyBalance.toResponse(scope: String) = AccountCurrencyBalanceResponse(
    code = code,
    currency = currency,
    asOf = asOf.toString(),
    scope = scope,
    debit = totalDebit,
    credit = totalCredit,
    net = net,
)

data class SubLedgerBalancesResponse(val asOf: String, val balances: List<SubLedgerBalanceResponse>)

private fun SubLedgerBalance.toResponse() = SubLedgerBalanceResponse(
    subAccountId = subAccountId,
    currency = currency,
    totalDebit = totalDebit,
    totalCredit = totalCredit,
    net = net,
)

private fun TrialBalance.toResponse() = TrialBalanceResponse(
    asOf = asOf.toString(),
    scope = scope.name,
    totalDebit = totalDebit,
    totalCredit = totalCredit,
    balanced = isBalanced,
    lines = lines.map {
        TrialBalanceLineResponse(
            glAccountId = it.glAccountId,
            code = it.code,
            name = it.name,
            type = it.type.name,
            currency = it.currency,
            totalDebit = it.totalDebit,
            totalCredit = it.totalCredit,
            net = it.net,
        )
    },
)

data class ReplayBookedChangesRequest(val from: String, val to: String, val dryRun: Boolean = true)

data class ReplayBookedChangesResponse(
    val dryRun: Boolean,
    val from: String,
    val to: String,
    val journalEntriesScanned: Int,
    val bookedChangeEvents: Int,
    val accountsTouched: Int,
    val netDeltaByCurrency: Map<String, BigDecimal>,
)

private fun ReplayBookedChangesResult.toResponse() = ReplayBookedChangesResponse(
    dryRun = dryRun,
    from = from.toString(),
    to = to.toString(),
    journalEntriesScanned = journalEntriesScanned,
    bookedChangeEvents = bookedChangeEvents,
    accountsTouched = accountsTouched,
    netDeltaByCurrency = netDeltaByCurrency,
)

/**
 * Response header on `POST /api/v1/journals`: `true` when the idempotency key had already been posted
 * and the call only replayed it, `false` when this call posted the journal (#10904).
 */
const val IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed"

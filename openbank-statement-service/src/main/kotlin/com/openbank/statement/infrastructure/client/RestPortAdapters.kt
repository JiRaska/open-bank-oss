// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.infrastructure.client

import com.openbank.statement.application.port.out.AccountInfoPort
import com.openbank.statement.application.port.out.BalancePort
import com.openbank.statement.application.port.out.BookedEntryPort
import com.openbank.statement.application.port.out.DocumentServiceException
import com.openbank.statement.application.port.out.DocumentTemplatePort
import com.openbank.statement.application.port.out.PocketAccountInfo
import com.openbank.statement.application.port.out.RenderedDocument
import com.openbank.statement.application.usecase.NotViableAccountException
import com.openbank.statement.domain.model.BalanceAnchor
import com.openbank.statement.domain.model.CreditDebit
import com.openbank.statement.domain.model.StatementEntry
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.WebApplicationException
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The booked entries of a statement window, built from the ledger postings that make up the booked
 * balance (balance-service), described by transaction-service where a payment transaction exists.
 *
 * Why the postings and not the transaction list (#17802): the closing balance the statement must
 * reconcile to is the sum of ledger postings, and a posting does not always have a COMPLETED
 * transaction row - interest capitalization and billing fees post to the ledger directly, and the
 * ledger leg of a cross-currency exchange sits on a transaction whose own currency is the other
 * pocket's. Sourcing entries from transactions alone made every such pocket unreconcilable, and
 * permanently so, because the next period's opening is derived from the closing it failed to mint.
 * Postings define amount, direction and window (entry date, the key the point-in-time balance
 * uses); the transaction only supplies the human-facing reference and description.
 *
 * Sign convention: a negative delta becomes [CreditDebit.DBIT]; the entry amount is non-negative
 * (ADR-0035 section E).
 */
@ApplicationScoped
class BookedEntryRestAdapter @Inject constructor(
    @RestClient private val transactions: TransactionRestClient,
    @RestClient private val balances: BalanceRestClient,
) : BookedEntryPort {

    override fun bookedEntries(
        accountId: UUID,
        currency: String,
        from: LocalDate,
        to: LocalDate,
    ): Uni<List<StatementEntry>> =
        fetchAllMovements(accountId, currency, from.toString(), to.toString(), offset = 0, acc = emptyList())
            .flatMap { postings ->
                if (postings.isEmpty()) {
                    Uni.createFrom().item(emptyList())
                } else {
                    // Enrichment window: a transaction may be booked a day either side of its ledger
                    // entry date, so widen it; whatever is still not found is described generically.
                    fetchAllPages(
                        accountId,
                        from.minusDays(ENRICH_MARGIN_DAYS).toString(),
                        to.plusDays(ENRICH_MARGIN_DAYS).toString(),
                        offset = 0,
                        acc = emptyList(),
                    )
                        .map { dtos ->
                            val byId = dtos.filter { it.id != null }.associateBy { it.id!! }
                            postings.map { it.toEntry(currency, byId[it.transactionId]) }
                        }
                }
            }

    // Fail-closed paging, same contract as the transaction read: a short page ends the loop, and a
    // window beyond MAX_ENTRIES fails loudly rather than minting a truncated statement.
    private fun fetchAllMovements(
        accountId: UUID,
        currency: String,
        from: String,
        to: String,
        offset: Int,
        acc: List<BalanceMovementDto>,
    ): Uni<List<BalanceMovementDto>> =
        balances.movements(accountId, currency, from, to, MOVEMENT_PAGE_SIZE, offset).flatMap { resp ->
            val all = acc + resp.movements
            when {
                resp.movements.size < MOVEMENT_PAGE_SIZE -> Uni.createFrom().item(all)
                all.size >= MAX_ENTRIES -> Uni.createFrom().failure(
                    IllegalStateException(
                        "ledger-posting pagination exceeded $MAX_ENTRIES entries for account $accountId " +
                            "($from..$to) - refusing to mint a possibly-truncated statement",
                    ),
                )
                else -> fetchAllMovements(accountId, currency, from, to, offset + MOVEMENT_PAGE_SIZE, all)
            }
        }

    // The transaction-service search is paged (limit defaults to 50, coerced to max 200) and carries
    // no currency filter; it is read only to describe postings, never to decide an amount.
    private fun fetchAllPages(
        accountId: UUID,
        from: String,
        to: String,
        offset: Int,
        acc: List<TransactionDto>,
    ): Uni<List<TransactionDto>> =
        transactions.searchByAccount(accountId, from, to, "COMPLETED", PAGE_SIZE, offset).flatMap { resp ->
            val all = acc + resp.data
            when {
                resp.data.size < PAGE_SIZE -> Uni.createFrom().item(all)
                all.size >= MAX_ENTRIES -> Uni.createFrom().failure(
                    IllegalStateException(
                        "booked-entry pagination exceeded $MAX_ENTRIES entries for account $accountId " +
                            "($from..$to) - refusing to mint a possibly-truncated statement",
                    ),
                )
                else -> fetchAllPages(accountId, from, to, offset + PAGE_SIZE, all)
            }
        }

    private companion object {
        /** transaction-service coerces `limit` into 1..200 - ask for the max to minimize round-trips. */
        const val PAGE_SIZE = 200

        /** balance-service coerces `limit` into 1..1000. */
        const val MOVEMENT_PAGE_SIZE = 1000

        /** Hard cap guarding against a non-terminating upstream; far beyond any real month. */
        const val MAX_ENTRIES = 20_000

        const val ENRICH_MARGIN_DAYS = 3L

        const val UNDESCRIBED_POSTING = "Ledger posting"
    }

    private fun BalanceMovementDto.toEntry(pocketCurrency: String, tx: TransactionDto?): StatementEntry {
        val signed = delta ?: BigDecimal.ZERO
        val posted = entryDate?.let(LocalDate::parse) ?: LocalDate.EPOCH
        return StatementEntry(
            entryRef = tx?.referenceNumber ?: journalEntryId.orEmpty(),
            amount = signed.abs(),
            currency = pocketCurrency,
            creditDebit = if (signed.signum() < 0) CreditDebit.DBIT else CreditDebit.CRDT,
            bookingDate = posted,
            valueDate = tx?.valueDate?.let(LocalDate::parse) ?: posted,
            description = tx?.description ?: tx?.type ?: UNDESCRIBED_POSTING,
            counterparty = null,
        )
    }
}

@ApplicationScoped
class BalanceRestAdapter @Inject constructor(@RestClient private val client: BalanceRestClient) : BalancePort {

    override fun closingBalance(accountId: UUID, currency: String, asOf: LocalDate): Uni<BalanceAnchor> =
        // Point-in-time read (balance-service >= 1.3.0): pass `asOf` so the upstream rewinds the booked
        // balance to the end-of-day balance as of that date. This anchors statement opening/closing at
        // the true period boundaries; with the upstream projection ledger empty it degrades to the
        // current balance (unchanged from prior behavior).
        client.pocketBalance(accountId, currency, asOf.toString())
            .onFailure(
                ::isNoBalanceRow,
            ).recoverWithItem(BalanceDto(currency = currency, bookedAmount = BigDecimal.ZERO))
            .map { dto ->
                BalanceAnchor(dto.bookedAmount ?: BigDecimal.ZERO, dto.currency ?: currency, asOf)
            }

    // balance-service creates a pocket's balance row on its first posting, so an ACTIVE pocket that
    // has never moved has no row and the read answers 404 (14 such pockets failed every close as
    // UPSTREAM, #17802). "No row" means a booked balance of zero - and it is safe to say so only
    // because reconciliation still has to net the window's postings to that zero: a pocket that does
    // have postings but no row fails as RECONCILIATION instead of being waved through.
    private fun isNoBalanceRow(t: Throwable): Boolean = t is WebApplicationException && t.response?.status == NOT_FOUND

    private companion object {
        const val NOT_FOUND = 404
    }
}

@ApplicationScoped
class AccountInfoRestAdapter @Inject constructor(
    @RestClient private val client: AccountRestClient,
    @RestClient private val partyClient: PartyRestClient,
) : AccountInfoPort {

    override fun pocketAccount(accountId: UUID): Uni<PocketAccountInfo> = client.account(accountId).chain { acct ->
        // account-service's account-by-id returns a single primary `currencyCode`, not the pocket
        // set, so enumerate the real ACTIVE currency pockets via /pockets (ADR-0024). The IBAN is the
        // account's `accountNumber`; the holder name lives in party-service (resolved via partyId)
        // — without these the rendered statement showed a blank IBAN and empty holder.
        val iban = acct.accountNumber.orEmpty()
        if (iban.isBlank()) {
            return@chain Uni.createFrom().failure(
                NotViableAccountException(accountId, "blank IBAN — debris account (#862)"),
            )
        }
        client.pockets(accountId).chain { resp ->
            val activeCurrencies = resp.pockets.filter { it.status == "ACTIVE" }.mapNotNull { it.currencyCode }
            if (activeCurrencies.isEmpty()) {
                return@chain Uni.createFrom().failure(
                    NotViableAccountException(accountId, "no active pockets — debris account (#862)"),
                )
            }
            holderName(acct.partyId).map { holder ->
                PocketAccountInfo(
                    accountId = acct.id ?: accountId,
                    iban = iban,
                    holderName = holder,
                    currencies = activeCurrencies,
                )
            }
        }
    }

    // Resolve the holder's legal name from party-service. Degrades to an empty name (rather than
    // failing the whole statement render) if the party can't be resolved — the IBAN + amounts still
    // render; a missing name is a soft gap, not a reason to deny the document.
    private fun holderName(partyId: UUID?): Uni<String> = if (partyId == null) {
        Uni.createFrom().item("")
    } else {
        partyClient.party(partyId)
            .map { it.legalName ?: "" }
            .onFailure().recoverWithItem("")
    }
}

/**
 * Calls document-service's non-persisting template preview flow (ADR-0248): list the PUBLISHED
 * templates to find the requested code's `bodyHtml` (there is no get-by-code route), then merge the
 * Handlebars data into it via `/api/v1/documents/templates/preview`. Neither call persists anything;
 * a failure at either step degrades only the caller's one endpoint, never the rest of
 * statement-service (fail-closed reconciliation, camt.053/MT940/PDF render are unaffected).
 */
@ApplicationScoped
class DocumentTemplateRestAdapter @Inject constructor(@RestClient private val client: DocumentRestClient) :
    DocumentTemplatePort {

    override fun renderTemplate(templateCode: String, data: Map<String, Any?>): Uni<RenderedDocument> =
        client.listTemplates(TEMPLATE_LIST_LIMIT)
            .onFailure().transform { e ->
                DocumentServiceException("document-service template list call failed for $templateCode", e)
            }
            .flatMap { templates -> renderFromTemplate(templateCode, data, templates) }

    private fun renderFromTemplate(
        templateCode: String,
        data: Map<String, Any?>,
        templates: List<DocumentTemplateDto>,
    ): Uni<RenderedDocument> {
        val bodyHtml = templates.firstOrNull { it.code == templateCode && it.status == "PUBLISHED" }?.bodyHtml
        return if (bodyHtml == null) {
            Uni.createFrom().failure(
                DocumentServiceException("no PUBLISHED document-service template found for code=$templateCode"),
            )
        } else {
            client.preview(PreviewTemplateRequestDto(bodyHtml, data))
                .onFailure().transform { e ->
                    DocumentServiceException("document-service preview call failed for $templateCode", e)
                }
                .map { resp ->
                    RenderedDocument(contentType = "text/html; charset=utf-8", body = resp.renderedHtml.orEmpty())
                }
        }
    }

    private companion object {
        /** The API max (`GET /templates` is bounded, not cursor-paginated) — plenty for the small,
         *  fixed set of PUBLISHED templates this platform seeds. */
        const val TEMPLATE_LIST_LIMIT = 200
    }
}

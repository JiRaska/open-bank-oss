// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.adapter

import com.openbank.billing.application.port.out.AccountBilling
import com.openbank.billing.application.port.out.AccountContextPort
import com.openbank.billing.application.port.out.AccountPartyLookupPort
import com.openbank.billing.application.port.out.AccountingClassSource
import com.openbank.billing.application.port.out.BillableAccountDiscoveryPort
import com.openbank.billing.application.port.out.BillableAccountsPage
import com.openbank.billing.application.port.out.ProductRevisionPort
import com.openbank.billing.application.port.out.RevisionTerms
import com.openbank.billing.application.port.out.RevisionTermsUnreadableException
import com.openbank.billing.domain.BillableFee
import com.openbank.billing.infrastructure.client.AccountRestClient
import com.openbank.billing.infrastructure.client.BalanceRestClient
import com.openbank.billing.infrastructure.client.PriceComponentDto
import com.openbank.billing.infrastructure.client.ProductCatalogRestClient
import com.openbank.billing.infrastructure.client.RevisionDto
import com.openbank.libs.product.FeeContext
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.WebApplicationException
import org.eclipse.microprofile.rest.client.inject.RestClient

/**
 * Resolves the account's product + fee-evaluation context by reading account-service and
 * balance-service (ADR-0143 phase 2c, read path). Fail-closed: if the account cannot be read the
 * whole assessment is skipped (returns null); if the balance cannot be read, `balance` is left
 * null so balance-conditioned waivers fail closed (charge) rather than waive on a missing input.
 *
 * `monthlyTurnover` / `aggregatePocketBalance` / `segment` are not yet exposed by any read port,
 * so they stay null — waivers that reference them fail closed until those ports land.
 */
@ApplicationScoped
class RestAccountContextPort(
    @RestClient private val accounts: AccountRestClient,
    @RestClient private val balances: BalanceRestClient,
) : AccountContextPort {

    override suspend fun resolve(accountId: String, currency: String): AccountBilling? {
        val account = runCatching { accounts.getAccount(accountId).awaitSuspending() }.getOrNull()
            ?: return null
        val balance = readBalance(accountId, currency)
        val context = FeeContext(
            balance = balance.amount,
            monthlyTurnover = null,
            aggregatePocketBalance = null,
            segment = null,
            currency = currency,
        )
        return AccountBilling(
            productId = account.productId,
            context = context,
            openedAt = account.openedAt?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() },
            balanceUnavailable = balance.unavailable,
        )
    }

    private data class BalanceRead(val amount: java.math.BigDecimal?, val unavailable: Boolean)

    /**
     * Only balance-service's own `BALANCE_ROW_ABSENT` 404 (a stable code in its openapi `NotFound`) is a
     * genuinely absent balance record; any other failure, a bare or routing 404 included, is an outage and is flagged [BalanceRead.unavailable] so `decision-mode: ir` retries it
     * instead of persisting a final skip. Cancellation is never swallowed.
     *
     * The absent record stays a PERSISTENT `INPUT_UNKNOWN` skip, deliberately not a retry: an account that
     * was never funded may have no balance record for the whole cycle, so retrying would hold day-close
     * indefinitely for a fact a rerun cannot produce. The skip is counted and corrected manually if needed.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private suspend fun readBalance(accountId: String, currency: String): BalanceRead = try {
        BalanceRead(balances.getBalance(accountId, currency).awaitSuspending()?.bookedAmount, unavailable = false)
    } catch (e: kotlin.coroutines.cancellation.CancellationException) {
        throw e
    } catch (e: WebApplicationException) {
        BalanceRead(null, unavailable = !rowAbsent(e))
    } catch (e: Exception) {
        BalanceRead(null, unavailable = true)
    }

    /**
     * True only for balance-service's documented "pocket never posted to" 404; an unreadable body is not it.
     * The body IS readable here: the reactive client's DefaultMicroprofileRestClientExceptionMapper calls
     * `response.bufferEntity()` before wrapping the response in the WebApplicationException (Quarkus 3.40).
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun rowAbsent(e: WebApplicationException): Boolean {
        val response = e.response ?: return false
        if (response.status != NOT_FOUND) return false
        return try {
            val body = (response.entity as? String) ?: response.readEntity(String::class.java)
            body?.contains(BALANCE_ROW_ABSENT) == true
        } catch (ignored: RuntimeException) {
            false
        }
    }

    private companion object {
        const val NOT_FOUND = 404
        const val BALANCE_ROW_ABSENT = "\"BALANCE_ROW_ABSENT\""
    }
}

/**
 * Discovers the billing sweep's account batch from account-service's fleet-wide
 * `GET /api/v1/accounts/active` (ADR-0143 / issue #548 follow-up). Deliberately NOT
 * fail-open: an error propagates so the scheduler aborts (and logs) the sweep instead of
 * silently billing a partial batch — the monthly re-run is idempotent per
 * (cycleId, accountId, currency), so an aborted sweep is safely retried.
 */
@ApplicationScoped
class RestBillableAccountDiscoveryPort(@RestClient private val accounts: AccountRestClient) :
    BillableAccountDiscoveryPort {

    override suspend fun activeAccounts(limit: Int, afterCursor: String?): BillableAccountsPage {
        val page = accounts.listActiveAccounts(limit, afterCursor).awaitSuspending()
        return BillableAccountsPage(
            accountIds = page.data.map { it.id },
            nextCursor = if (page.pagination.hasNextPage) page.pagination.nextCursor else null,
        )
    }
}

/**
 * Reads billing terms from the catalog by PINNED revision (ADR-0341 D2): fee amounts from the
 * revision's AMOUNT price components, the accounting class from its `accountingClass` attribute.
 *
 * Deliberately does NOT swallow a catalog-read failure into an empty fee list: found live during
 * real-environment verification (product-catalog scaled to zero) that a `runCatching { ... }
 * .getOrDefault(emptyList())` here silently reported "this product has zero billable fees" whenever
 * the catalog was merely unreachable -- indistinguishable from a product that genuinely has none, and
 * the OPPOSITE of every other read port in this file, which all fail closed. A transient catalog blip
 * during the monthly sweep would otherwise silently under-charge every account for that cycle. Let
 * the exception propagate; [com.openbank.billing.application.usecase.FeeAssessmentService] converts
 * it into an explicit `skipReason`.
 *
 * Terms are cached by revision id and nothing else. That is safe only because a PUBLISHED or
 * SUPERSEDED revision is immutable (the catalog database refuses any change to its content); a DRAFT
 * revision is never cached, and is never returned by the lookup that produces a pin.
 */
@ApplicationScoped
class RestProductRevisionPort(
    @RestClient private val catalog: ProductCatalogRestClient,
    private val meters: MeterRegistry,
) : ProductRevisionPort {

    private val cache = object : LinkedHashMap<String, RevisionTerms>(CACHE_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RevisionTerms>?) = size > CACHE_CAPACITY
    }

    override suspend fun publishedRevisionIdFor(productId: String, effectiveAt: java.time.Instant?): String? {
        val asOf = lookup(productId, effectiveAt?.toString())
        if (asOf != null || effectiveAt == null) return asOf
        // Nothing was published as far back as the account's opening: it predates the catalog's first
        // revision (every account that existed when the catalog was introduced). The catalog holds no
        // older terms for it, so the revision effective now is the only one there is. COUNTED, because
        // an account that falls back here is priced by a revision that did not exist when it was opened.
        val current = lookup(productId, null)
        if (current != null) {
            meters.counter("openbank.billing.revision_pin.fallback_to_current").increment()
            log.warnf("no revision of product %s was effective at %s; pinning the current one", productId, effectiveAt)
        }
        return current
    }

    private suspend fun lookup(productId: String, effectiveAt: String?): String? = try {
        catalog.getPublishedRevisionForLegacyProduct(productId, effectiveAt).awaitSuspending().id
    } catch (e: WebApplicationException) {
        // The catalog's own 404 means "unknown product / nothing published"; every other status is a fault.
        if (e.response.status == NOT_FOUND) null else throw e
    }

    private val log = org.jboss.logging.Logger.getLogger(RestProductRevisionPort::class.java)

    override suspend fun terms(revisionId: String, currency: String): RevisionTerms {
        val cached = synchronized(cache) { cache[revisionId] }
        val all = cached ?: loadTerms(revisionId)
        return all.copy(fees = all.fees.filter { it.currency == currency })
    }

    private suspend fun loadTerms(revisionId: String): RevisionTerms {
        val revision = catalog.getRevision(revisionId).awaitSuspending()
        require(revision.id == revisionId) { "catalog answered revision ${revision.id} for $revisionId" }
        val terms = toTerms(revision)
        if (terms.accountingClassSource == AccountingClassSource.DERIVED_FROM_LEGACY_PRODUCT_TYPE) {
            meters.counter("openbank.billing.accounting_class.derived", "source", "legacy_product_type").increment()
        }
        // Only an immutable revision may be cached.
        if (revision.state == "PUBLISHED" || revision.state == "SUPERSEDED") {
            synchronized(cache) { cache[revisionId] = terms }
        }
        return terms
    }

    private fun toTerms(revision: RevisionDto): RevisionTerms {
        val attributes = revision.content.attributes
        val explicit = (attributes["accountingClass"] as? String)?.takeIf(String::isNotBlank)
        val derived = if (explicit == null) {
            LegacyProductTypes.accountingClassOf(attributes["productType"] as? String)
        } else {
            null
        }
        val legacyFees = legacyFeesOf(revision)
        val prices = revision.content.prices
        val selection = if (prices.any { it.role != null }) {
            FeeComponentSelection.byRole(prices, legacyFees)
        } else {
            FeeComponentSelection.byLegacyMatch(prices, legacyFees)
        }
        reportDropped(revision.id, selection.dropped)
        return RevisionTerms(
            revisionId = revision.id,
            accountingClass = explicit ?: derived,
            accountingClassSource = when {
                explicit != null -> AccountingClassSource.REVISION
                derived != null -> AccountingClassSource.DERIVED_FROM_LEGACY_PRODUCT_TYPE
                else -> AccountingClassSource.NONE
            },
            fees = selection.usable.map { price -> toFee(price, legacyFees[price.code]) },
            feeBearing = selection.feeBearing,
            droppedFeeComponents = selection.dropped.size,
            noFeeIdentityComponents = selection.noIdentity,
            revisionWithoutIr = revision.content.behaviour?.isNull ?: true,
            shadowRevision = RevisionIdentityMetadata.parse(
                revision.id,
                revision.number,
                revision.content.behaviour,
                revision.irSignature,
                revision.state,
            ),
        )
    }

    @Suppress("TooGenericExceptionCaught")
    private fun legacyFeesOf(revision: RevisionDto): Map<String, LegacyFees.LegacyFee> = try {
        LegacyFees.byPriceCode(revision.content.attributes[LEGACY_DOCUMENT] as? String)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        throw RevisionTermsUnreadableException("revision ${revision.id}: embedded v1 document unreadable", e)
    }

    /** A component billing cannot price is DROPPED, never silently: counted and logged by reason. */
    private fun reportDropped(revisionId: String, dropped: List<Pair<String, String>>) {
        dropped.forEach { (code, reason) ->
            meters.counter("openbank.billing.fee.component.dropped", "reason", reason).increment()
            log.warnf("revision %s: fee component %s is not billable: %s", revisionId, code, reason)
        }
    }

    private fun toFee(price: PriceComponentDto, meta: LegacyFees.LegacyFee?) = BillableFee(
        feeId = meta?.id ?: price.code,
        name = meta?.name ?: price.code,
        type = meta?.type ?: (price.cadence ?: "UNSPECIFIED"),
        amount = price.value,
        currency = checkNotNull(price.currency),
        waivable = meta?.waivable ?: false,
        waiveCondition = meta?.waiveCondition,
    )

    private companion object {
        const val LEGACY_DOCUMENT = "legacyDocument"
        const val NOT_FOUND = 404
        const val CACHE_CAPACITY = 512
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * Reads an account's owning party id from account-service (ADR-0248 annual fee-summary
 * `partyRef`). Fail-closed like [RestAccountContextPort]: an unreadable account or a response
 * with no `partyId` returns `null` rather than fabricating a value — the caller skips that
 * account for this run instead of publishing a summary with a placeholder party reference.
 */
@ApplicationScoped
class RestAccountPartyLookupPort(@RestClient private val accounts: AccountRestClient) : AccountPartyLookupPort {

    override suspend fun partyIdFor(accountId: String): String? {
        return runCatching { accounts.getAccount(accountId).awaitSuspending() }
            .onFailure { if (it is kotlinx.coroutines.CancellationException || it is Error) throw it }
            .getOrNull()?.partyId
    }
}

/**
 * Which of a revision's price components billing charges as fees (catalog #13230). Pure: no I/O, no
 * metrics -- [RestProductRevisionPort] reports what it returns as dropped.
 */
internal object FeeComponentSelection {
    private const val FEE_ROLE = "FEE"

    data class FeeSelection(
        val usable: List<PriceComponentDto>,
        val dropped: List<Pair<String, String>>,
        val feeBearing: Boolean,
        val noIdentity: Int,
    )

    /**
     * A revision whose components carry a role (catalog #13230): a FEE is billed, and nothing else ever is --
     * a LIMIT, THRESHOLD or RATE is not a fee whatever its kind or code. This is what lets a product defined
     * only in the v2 kernel, with no embedded v1 document, be billed at all. A FEE billing cannot price (no
     * currency, or not an AMOUNT) is dropped loudly.
     *
     * Fee-id continuity: the idempotency key is (cycle, account, feeId, currency), so a fee must keep its
     * id when the account's pin moves from a pre-role revision to a roled one, or the same fee would be
     * charged twice in one cycle. When the revision embeds a v1 document, a FEE is therefore billed ONLY if
     * its code is a legacy-derived code, and it takes that legacy fee's id, name and waiver. A FEE with any
     * other code in such a revision has no id that is stable across the cutover; it is dropped loudly
     * (`NOT_IN_LEGACY_DOCUMENT`), never billed under a fresh id. Without an embedded document there is no
     * earlier id to collide with, so the component code is the id.
     */
    fun byRole(prices: List<PriceComponentDto>, legacyFees: Map<String, LegacyFees.LegacyFee>): FeeSelection {
        val fees = prices.filter { it.role == FEE_ROLE }
        val identified = if (legacyFees.isEmpty()) fees else fees.filter { it.code in legacyFees }
        val usable = identified.filter { it.kind == "AMOUNT" && it.currency != null }
        val dropped = (fees - usable.toSet()).map {
            it.code to when {
                it !in identified -> "NOT_IN_LEGACY_DOCUMENT"
                it.kind != "AMOUNT" -> "NON_AMOUNT_KIND"
                else -> "NULL_CURRENCY"
            }
        }
        // An AMOUNT with no role in a revision that otherwise has roles cannot be classified: counted as a
        // component billing does not know to be a fee, never billed.
        val unclassified = prices.count { it.role == null && it.kind == "AMOUNT" }
        // a v1 fee the document declares but no FEE component carries is a fee the bill silently lacks
        val missing = (legacyFees.keys - fees.map { it.code }.toSet()).sorted().map { it to "MISSING_PRICE_COMPONENT" }
        return FeeSelection(usable, dropped + missing, fees.isNotEmpty() || missing.isNotEmpty(), unclassified)
    }

    /**
     * LEGACY: a revision authored before roles existed, whose components say nothing about what they are.
     * A component is a fee only when it is one of the revision's legacy v1 fees (matched by the price code
     * the catalog derives from the fee id) -- the only place such a revision identifies a fee. Every other
     * component is not billed, and is not reported as dropped either, because it was never a fee. A
     * FEE_-coded component without an identity in the document IS reported (it looks like a fee billing
     * cannot place). Kept for every revision published before #13230; such revisions are immutable.
     */
    fun byLegacyMatch(prices: List<PriceComponentDto>, legacyFees: Map<String, LegacyFees.LegacyFee>): FeeSelection {
        val usable = prices.filter { it.code in legacyFees && it.kind == "AMOUNT" && it.currency != null }
        val dropped = droppedFeeComponents(prices, usable, legacyFees.keys)
        val noIdentity = prices.count { it.kind == "AMOUNT" && it.code !in legacyFees && !it.code.startsWith("FEE_") }
        return FeeSelection(usable, dropped, legacyFees.isNotEmpty() || dropped.isNotEmpty(), noIdentity)
    }

    /**
     * A legacy v1 fee the document declares but the revision has no price component for, plus every
     * fee component (legacy or fee-coded) that billing cannot price. Each is a fee the bill silently lacks.
     */
    private fun droppedFeeComponents(
        prices: List<PriceComponentDto>,
        usable: List<PriceComponentDto>,
        legacyCodes: Set<String>,
    ): List<Pair<String, String>> {
        val unusable = prices.filter { it !in usable && (it.code in legacyCodes || it.code.startsWith("FEE_")) }.map {
            val reason = when {
                it.code !in legacyCodes -> "NOT_IN_LEGACY_DOCUMENT"
                it.kind != "AMOUNT" -> "NON_AMOUNT_KIND"
                else -> "NULL_CURRENCY"
            }
            it.code to reason
        }
        val missing = (legacyCodes - prices.map { it.code }.toSet()).sorted().map { it to "MISSING_PRICE_COMPONENT" }
        return unusable + missing
    }
}

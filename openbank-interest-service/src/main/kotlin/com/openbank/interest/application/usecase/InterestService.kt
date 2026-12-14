// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.application.usecase

import com.openbank.interest.application.port.`in`.AccrualRunOutcome
import com.openbank.interest.application.port.`in`.AccrueInterestUseCase
import com.openbank.interest.application.port.`in`.CapitalizationRunOutcome
import com.openbank.interest.application.port.`in`.CapitalizeInterestUseCase
import com.openbank.interest.application.port.`in`.GetAccrualsUseCase
import com.openbank.interest.application.port.`in`.ManageRateConfigUseCase
import com.openbank.interest.application.port.out.AccountDirectoryPort
import com.openbank.interest.application.port.out.AccountSnapshot
import com.openbank.interest.application.port.out.CapitalizationPosting
import com.openbank.interest.application.port.out.CapitalizationReceipt
import com.openbank.interest.application.port.out.InterestAccrualRepository
import com.openbank.interest.application.port.out.InterestAccrualTransaction
import com.openbank.interest.application.port.out.InterestCapitalizationRepository
import com.openbank.interest.application.port.out.InterestIrDecisionPort
import com.openbank.interest.application.port.out.InterestRateConfigRepository
import com.openbank.interest.application.port.out.LedgerPostingPort
import com.openbank.interest.application.port.out.LedgerPostingRejectedException
import com.openbank.interest.application.port.out.RateRevisionPinRepository
import com.openbank.interest.application.port.out.TaxProfilePort
import com.openbank.interest.application.port.out.accrualOr
import com.openbank.interest.application.port.out.claimGross
import com.openbank.interest.domain.event.InterestRateChanged
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.domain.model.AccrualStatus
import com.openbank.interest.domain.model.AccrualSummary
import com.openbank.interest.domain.model.CatalogRevisionUnresolvableException
import com.openbank.interest.domain.model.CatalogSourcedRateException
import com.openbank.interest.domain.model.InterestAccrual
import com.openbank.interest.domain.model.InterestCapitalization
import com.openbank.interest.domain.model.InterestRateConfig
import com.openbank.interest.domain.model.InterestRateType
import com.openbank.interest.domain.model.RateConfigNotFoundException
import com.openbank.interest.domain.tax.TaxProfile
import com.openbank.interest.domain.tax.WithholdingTax
import com.openbank.interest.domain.tax.WithholdingTaxPolicy
import com.openbank.interest.infrastructure.observability.InterestCapitalizationMetrics
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import com.openbank.libs.domain.money.RoundingPolicy
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

@ApplicationScoped
@Suppress("LongParameterList")
class InterestService(
    private val configRepo: InterestRateConfigRepository,
    private val accrualRepo: InterestAccrualRepository,
    private val capitalizationRepo: InterestCapitalizationRepository,
    private val taxProfilePort: TaxProfilePort,
    private val ledgerPostingPort: LedgerPostingPort,
    private val accountDirectoryPort: AccountDirectoryPort,
    @ConfigProperty(name = "openbank.interest.day-count-convention", defaultValue = "ACT_365")
    private val defaultDayCount: String,
    @ConfigProperty(name = "openbank.interest.accruable-account-types", defaultValue = "CURRENT,SAVINGS")
    private val accruableAccountTypes: String,
    private val clock: Clock,
) : AccrueInterestUseCase,
    CapitalizeInterestUseCase,
    GetAccrualsUseCase,
    ManageRateConfigUseCase {

    @Inject
    constructor(
        configRepo: InterestRateConfigRepository,
        accrualRepo: InterestAccrualRepository,
        capitalizationRepo: InterestCapitalizationRepository,
        taxProfilePort: TaxProfilePort,
        ledgerPostingPort: LedgerPostingPort,
        accountDirectoryPort: AccountDirectoryPort,
        @ConfigProperty(name = "openbank.interest.day-count-convention", defaultValue = "ACT_365")
        defaultDayCount: String,
        @ConfigProperty(name = "openbank.interest.accruable-account-types", defaultValue = "CURRENT,SAVINGS")
        accruableAccountTypes: String,
    ) : this(
        configRepo,
        accrualRepo,
        capitalizationRepo,
        taxProfilePort,
        ledgerPostingPort,
        accountDirectoryPort,
        defaultDayCount,
        accruableAccountTypes,
        Clock.systemUTC(),
    )

    /**
     * FIELD injection, not a constructor parameter, for two reasons that both bite here. The primary
     * constructor already carries nine parameters and `config/detekt/detekt.yml` sets
     * `constructorThreshold: 9`, which fires AT the threshold — a tenth would fail the gate
     * (CLAUDE.md). And this class is constructed by hand in two unit tests, so a `lateinit` would
     * throw the moment the recovery path ran under them.
     *
     * Nullable on purpose: CDI supplies it in the running service, a hand-constructed instance
     * leaves it null, and every call site is `?.` — metrics must never be why a money path throws.
     */
    @Inject
    internal var capitalizationMetrics: InterestCapitalizationMetrics? = null

    /**
     * ADR-0341 revision pinning. Field injection for the same reasons as [capitalizationMetrics]
     * (nine-parameter constructor at the detekt threshold; hand-constructed in unit tests). Null
     * means "no pinning": the date-effective rate answers, exactly as before.
     */
    @Inject
    internal var revisionPins: RateRevisionPinRepository? = null

    /**
     * Which path decides the amounts (ADR-0352 §9). Field injection for the same reasons as
     * [capitalizationMetrics]. Null (a hand-constructed instance) and [InterestIrDecisionPort.LEGACY]
     * (`decision-mode: shadow`, the default) both mean the legacy arithmetic decides.
     */
    @Inject
    internal var irDecision: InterestIrDecisionPort? = null

    /** Required unit-of-work boundary; handmade tests must supply their explicit test double. */
    @Inject
    internal lateinit var accrualTransactions: InterestAccrualTransaction

    private val log = Logger.getLogger(InterestService::class.java)

    override fun accrue(request: AccrualRequest): Uni<InterestAccrual> =
        // The catalog pin and the day's accrual share one transaction. Read the existing natural
        // key before rate resolution so a retry still works after its config is deactivated.
        accrualTransactions.withAccrual {
            accrualRepo.findByNaturalKey(request.accountId, request.accrualDate, request.productId, request.currency)
                .flatMap { existing ->
                    if (existing != null) Uni.createFrom().item(existing) else accrueNew(request)
                }
        }.onFailure(CatalogRevisionUnresolvableException::class.java).invoke { e ->
            // The single counting point for BOTH callers (manual 409 and the daily run): once per event.
            if (e.unpinnedCatalogRate) {
                capitalizationMetrics?.catalogRateUnpinned()
            } else {
                capitalizationMetrics?.catalogRevisionUnresolved()
            }
        }.onFailure().recoverWithUni { failure ->
            // Recover only after the outer transaction has rolled back. Querying the winner
            // inside a transaction aborted by the V12 unique constraint cannot succeed.
            if (!failure.isAccrualConflict()) {
                Uni.createFrom().failure(failure)
            } else {
                accrualRepo.findByNaturalKey(
                    request.accountId,
                    request.accrualDate,
                    request.productId,
                    request.currency,
                ).flatMap { winner ->
                    if (winner != null) Uni.createFrom().item(winner) else Uni.createFrom().failure(failure)
                }
            }
        }

    private fun accrueNew(request: AccrualRequest): Uni<InterestAccrual> = resolveRate(request).flatMap { config ->
        if (config == null) {
            // Fails closed: no rate for this (account/product, currency) — see #1265. 422, not 500.
            Uni.createFrom().failure(
                RateConfigNotFoundException(request.productId, request.currency),
            )
        } else {
            val dailyRate = config.dayCount.dailyRate(config.annualRate, request.accrualDate)
            // Under `decision-mode: ir` the pinned revision's IR decides the amount (ADR-0352 §9, §10); null means
            // the IR does not govern this accrual (shadow mode, an operator override, an unpinned account).
            // `dailyRate` stays the config's informational rate either way.
            irDecision.accrualOr(request, config.id, dailyRate).flatMap { accruedAmount ->
                val accrual = InterestAccrual(
                    accountId = request.accountId,
                    productId = request.productId,
                    configId = config.id,
                    accrualDate = request.accrualDate,
                    balance = request.balance,
                    dailyRate = dailyRate,
                    accruedAmount = accruedAmount,
                    currency = request.currency,
                    createdAt = OffsetDateTime.now(clock),
                )
                accrualRepo.save(accrual)
            }
        }
    }

    /**
     * ADR-0341: the pinned revision's terms, never "the currently published" ones. An operator's
     * account-specific override still wins (an exception granted to one account). Otherwise an account
     * already pinned to a catalog revision keeps that revision's rate for life - a superseding revision
     * changes nothing for it - and an unpinned account accruing from a catalog-sourced rate is pinned to
     * it now. A purely operator-managed rate is untouched.
     */
    private fun resolveRate(request: AccrualRequest): Uni<InterestRateConfig?> {
        val pins = revisionPins
        return configRepo.findEffectiveRate(request.accountId, request.productId, request.accrualDate, request.currency)
            .flatMap { effective ->
                if (pins == null || effective?.accountId != null) {
                    Uni.createFrom().item(effective)
                } else {
                    pins.findPinnedConfig(request.accountId, request.productId, request.currency).flatMap { pinned ->
                        if (pinned != null) {
                            Uni.createFrom().item<InterestRateConfig?>(pinned)
                        } else {
                            // A pin ROW that does not resolve is a missing snapshot: it must fail here,
                            // before the effective-rate fallback is reachable (ADR-0341).
                            pins.hasPin(request.accountId, request.productId, request.currency)
                                .flatMap { exists -> unpinned(request, effective, pins, exists) }
                        }
                    }
                }
            }
    }

    private fun unpinned(
        request: AccrualRequest,
        effective: InterestRateConfig?,
        pins: RateRevisionPinRepository,
        pinRowExists: Boolean,
    ): Uni<InterestRateConfig?> = when {
        pinRowExists -> Uni.createFrom().failure(unresolvable(request))
        effective == null -> Uni.createFrom().nullItem<InterestRateConfig?>()
        else -> pins.hasCatalogHistory(request.accountId, request.productId, request.currency).flatMap { history ->
            if (history) {
                // Accrued under a catalog config before but no pin: the backfill missed it. Fail closed -
                // accruing at today's catalog rate would reprice the contract.
                Uni.createFrom().failure(unresolvable(request))
            } else {
                pins.pinIfCatalogSourced(request.accountId, request.productId, request.currency, effective)
                    .flatMap { wrote ->
                        // First writer wins: re-read so a concurrent pin is honoured.
                        pins.findPinnedConfig(request.accountId, request.productId, request.currency)
                            .flatMap { reread -> settle(request, effective, wrote, reread, pins) }
                    }
            }
        }
    }

    private fun unresolvable(request: AccrualRequest, unpinnedCatalogRate: Boolean = false) =
        CatalogRevisionUnresolvableException(
            request.accountId,
            request.productId,
            request.currency,
            unpinnedCatalogRate,
        )

    /**
     * After a pin attempt. A resolvable pin wins. A pin written by this call that does not resolve fails
     * visibly. Nothing written and nothing pinned: an operator-managed rate stands; a catalog-sourced
     * effective config with no resolvable pin is counted and fails closed.
     */
    private fun settle(
        request: AccrualRequest,
        effective: InterestRateConfig,
        wrote: Boolean,
        reread: InterestRateConfig?,
        pins: RateRevisionPinRepository,
    ): Uni<InterestRateConfig?> = when {
        reread != null -> Uni.createFrom().item<InterestRateConfig?>(reread)
        wrote -> Uni.createFrom().failure(unresolvable(request))
        else -> pins.isCatalogSourced(effective.id).flatMap { catalogSourced ->
            if (catalogSourced) {
                // A catalog-sourced rate with no resolvable pin: never accrue at "currently effective".
                log.warnf("catalog rate %s has no resolvable pin for account %s", effective.id, request.accountId)
                // Counted once, by the caller, as rate.unpinned (not also as revision.unresolved).
                Uni.createFrom().failure<InterestRateConfig?>(unresolvable(request, unpinnedCatalogRate = true))
            } else {
                Uni.createFrom().item<InterestRateConfig?>(effective)
            }
        }
    }

    /**
     * The daily accrual run: discover every ACTIVE interest-bearing account fleet-wide (paged via
     * account-service's ADR-0143 cursor list), read each one's booked balance, and post one accrual
     * for [date]. Returns the number of accruals actually written.
     *
     * Per-account resilience: a missing rate config, an unavailable balance, or a duplicate (the
     * `UNIQUE(account_id, accrual_date, product_id)` constraint — i.e. this account was already
     * accrued for [date], so the run is safely **idempotent** and re-runnable) collapses that one
     * account to a no-op (0), never aborting the batch. Accounts are processed sequentially
     * (`concatenate`) to keep a bounded, polite load on account-service.
     */
    override fun accrueAll(date: LocalDate): Uni<Int> = accrueAllWithOutcome(date).map {
        // A manual run must not answer "processed 0" over an outage it could not even list accounts in.
        check(!it.listingFailed) { it.firstFailure ?: "account listing failed" }
        it.accrued
    }

    override fun accrueAllWithOutcome(date: LocalDate): Uni<AccrualRunOutcome> {
        val accruableTypes = accruableAccountTypes.split(",").map {
            it.trim().uppercase()
        }.filter { it.isNotEmpty() }.toSet()
        return collectAccruableAccounts(cursor = null, acc = emptyList(), accruableTypes = accruableTypes)
            .map<List<AccountSnapshot>?> { it }
            .onFailure().recoverWithItem { _ ->
                log.errorf("accrual for %s: account listing failed - the run is not complete", date)
                null
            }
            .flatMap { accounts ->
                if (accounts == null) {
                    Uni.createFrom().item(
                        AccrualRunOutcome(0, 0, 0, "account listing failed (account-service unavailable)", true),
                    )
                } else if (accounts.isEmpty()) {
                    Uni.createFrom().item(AccrualRunOutcome(0, 0, 0, null))
                } else {
                    Multi.createFrom().iterable(accounts)
                        .onItem().transformToUniAndConcatenate { account -> accrueOneForDate(account, date) }
                        .collect().asList()
                        .map { results ->
                            AccrualRunOutcome(
                                accrued = results.count { it.state == AccrualState.ACCRUED },
                                failed = results.count { it.state == AccrualState.FAILED },
                                unavailable = results.count { it.state == AccrualState.UNAVAILABLE },
                                irRefused = results.count { it.state == AccrualState.IR_REFUSED },
                                firstFailure = results.filter { it.state != AccrualState.IR_REFUSED }
                                    .firstNotNullOfOrNull { it.reason },
                            )
                        }
                }
            }
    }

    /** Walk account-service's cursor pages, keeping only the accruable account types, until the
     *  cursor is exhausted. Page count is small (fleet-wide ACTIVE set); recursion depth == pages. */
    private fun collectAccruableAccounts(
        cursor: String?,
        acc: List<AccountSnapshot>,
        accruableTypes: Set<String>,
    ): Uni<List<AccountSnapshot>> = accountDirectoryPort.listActiveAccounts(cursor, ACCRUAL_PAGE_SIZE).flatMap { page ->
        val kept = acc + page.items.filter { it.accountType.uppercase() in accruableTypes }
        if (page.nextCursor == null) {
            Uni.createFrom().item(kept)
        } else {
            collectAccruableAccounts(page.nextCursor, kept, accruableTypes)
        }
    }

    /** Accrue one account for [date]. A zero/negative balance and a product with no rate are legitimate
     *  no-ops; a missing balance (account-service unavailable) and an accrual that threw are NOT - they
     *  are counted so the run cannot be reported as complete. Never fails the caller. */
    private fun accrueOneForDate(account: AccountSnapshot, date: LocalDate): Uni<AccountAccrualResult> =
        accountDirectoryPort.bookedBalance(account.id).flatMap { balance ->
            if (balance == null) {
                Uni.createFrom().item(
                    AccountAccrualResult(AccrualState.UNAVAILABLE, "balance unavailable for account ${account.id}"),
                )
            } else if (balance.booked.signum() <= 0) {
                Uni.createFrom().item(AccountAccrualResult(AccrualState.SKIPPED))
            } else {
                accrue(
                    AccrualRequest(
                        accountId = account.id,
                        productId = account.productId,
                        balance = balance.booked,
                        currency = balance.currency,
                        accrualDate = date,
                    ),
                ).map { AccountAccrualResult(AccrualState.ACCRUED) }
                    .onFailure().recoverWithItem { e -> classifyAccrualFailure(account, e, log) }
            }
        }

    /**
     * Capitalizes one `(account, product)` period (ADR-0033 §B/§D): claim → post to the GL → commit.
     *
     * ### The claim, and why it exists
     *
     * The ledger idempotency key is the capitalization's business identity
     * (`account, product, periodTo`) and carries **no amount** — on purpose: a key that varied with
     * the amount would not collide on a retry, it would post a SECOND journal and double-credit the
     * customer. That makes the key amount-blind, so the accrual set the ledger is told about and the
     * accrual set the capitalization row records MUST be pinned to be the same set. Reading it twice
     * is not enough: `findPendingCapitalization` has no lower date bound, so an accrual backfilled
     * for an earlier date between the two reads silently enlarges the second one. The ledger would
     * then replay the first journal (100) while this service committed the second amount (120), and
     * the withholding remittance would pay real cash on 20 CZK the customer never received.
     *
     * So the set is **claimed** — flipped `ACCRUING → CAPITALIZING` in its own committed transaction
     * — before anything is posted, and only a claimed set is ever credited.
     *
     * ### Crash recovery
     *
     * A crash at any point after the claim leaves the set `CAPITALIZING`. An explicit retry of
     * `capitalize(accountId, productId, toDate, synthetic)` must use the same classification as the
     * frozen claim; a mismatch is refused before posting. Background recovery has no request
     * context and instead replays the classification stored on the claim. Both paths re-derive the
     * identical gross/net/tax and idempotency key, so the ledger collapses the replay onto the journal
     * it already booked (or books it now, if the crash preceded the post). An accrual backfilled
     * after the claim is `ACCRUING`, outside it, and falls into the next period — it is not part of
     * the credit the ledger booked.
     *
     * A claim held for a *different* period end is refused because completing it under this
     * `toDate` would mint a second key and post a second journal ([inFlightClaimFailure]). A legacy
     * or internally inconsistent classification is also refused; an explicit retry whose request
     * classification differs from the frozen claim is rejected before posting.
     */
    override fun capitalize(
        accountId: UUID,
        productId: String,
        toDate: LocalDate,
        synthetic: Boolean,
    ): Uni<InterestCapitalization> = capitalizeWithExpectedClassification(accountId, productId, toDate, synthetic)

    /** A recovery has no request context; the durable claim alone selects the Ledger route. */
    private fun capitalizeForRecovery(
        accountId: UUID,
        productId: String,
        toDate: LocalDate,
    ): Uni<InterestCapitalization> = capitalizeWithExpectedClassification(accountId, productId, toDate, null)

    /** A null expected classification is reserved for recovery and can never create a fresh claim. */
    private fun capitalizeWithExpectedClassification(
        accountId: UUID,
        productId: String,
        toDate: LocalDate,
        expectedSynthetic: Boolean?,
    ): Uni<InterestCapitalization> = accrualRepo.findClaimedForCapitalization(accountId, productId).flatMap { claimed ->
        when {
            claimed.isEmpty() ->
                if (expectedSynthetic == null) {
                    Uni.createFrom().failure(IllegalStateException("No outstanding capitalization claim to recover"))
                } else {
                    claimAndCapitalize(accountId, productId, toDate, expectedSynthetic)
                }
            claimed.all { it.claimedPeriodTo == toDate } -> {
                val claimedSynthetic = claimed.claimSynthetic()
                if (expectedSynthetic != null && claimedSynthetic != expectedSynthetic) {
                    Uni.createFrom().failure(CapitalizationClaimClassificationConflictException())
                } else {
                    capitalizeSet(accountId, productId, toDate, claimed, true, claimedSynthetic)
                }
            }
            else -> Uni.createFrom().failure(inFlightClaimFailure(accountId, productId, toDate, claimed))
        }
    }

    /** No claim outstanding: take a fresh `ACCRUING` set and claim it for [toDate]. */
    private fun claimAndCapitalize(
        accountId: UUID,
        productId: String,
        toDate: LocalDate,
        synthetic: Boolean,
    ): Uni<InterestCapitalization> =
        accrualRepo.findPendingCapitalization(accountId, productId, toDate).flatMap { accruals ->
            if (accruals.isEmpty()) {
                Uni.createFrom().failure(IllegalStateException("No pending accruals to capitalize"))
            } else {
                capitalizeSet(accountId, productId, toDate, accruals, false, synthetic)
            }
        }

    /**
     * A `CAPITALIZING` set claimed for another period end. Capitalizing it to [toDate] would derive a
     * different idempotency key from the one the interrupted attempt used, so the ledger would not
     * recognise the replay and would post a SECOND journal — for accruals the first journal may
     * already have credited. There is no safe guess, so refuse and name the retry that fixes it.
     */
    private fun inFlightClaimFailure(
        accountId: UUID,
        productId: String,
        toDate: LocalDate,
        claimed: List<InterestAccrual>,
    ): IllegalStateException {
        val periods = claimed.mapNotNull { it.claimedPeriodTo }.distinct().sorted()
        return IllegalStateException(
            "Refusing to capitalize account=$accountId product=$productId to periodTo=$toDate: " +
                "${claimed.size} accrual(s) are already CAPITALIZING, claimed for $periods. Complete that " +
                "capitalization first by retrying capitalize(account, product, ${periods.firstOrNull()}) — " +
                "it is idempotent and will collapse onto the journal the interrupted attempt booked. " +
                "Capitalizing the same accruals to a different period end would post a SECOND journal.",
        )
    }

    /**
     * A pending set spanning several currencies has no single correct capitalization: the accrued
     * numerics are not commensurable (summing 100 CZK and 5 EUR into "105" is nonsense), and
     * [WithholdingTaxPolicy] assesses per currency (§E — only CZK is withheld in v1), so folding
     * them would also withhold against the wrong base. There is no safe guess, so refuse loudly and
     * leave every accrual `ACCRUING`.
     *
     * NOTE (issue #1265): this is now a **defence-in-depth assertion, expected to be unreachable**.
     * Two structural changes closed the path that used to feed it a mixed set: [InterestRateConfig]
     * now carries a `currency` and `accrue` resolves a rate only in the accrual's own currency
     * (an account can no longer accrue in a currency it has no rate for — it fails closed with
     * [RateConfigNotFoundException]), and the `interest_accruals` UNIQUE key includes `currency`
     * (V12), so two same-date rows in different currencies can never collapse into one capitalize
     * set. It is kept — not deleted — because it is the last guard before money is posted, and a
     * future writer for [AccrualStatus.REVERSED] / [AccrualStatus.SUSPENDED], a manual DB edit, or a
     * data migration could still fabricate a mixed set; better to refuse loudly than to sum
     * incommensurable currencies. If it ever fires in practice, that is a real bug upstream, not an
     * operator-actionable state — do not tell a caller to "split the accruals" as if that were a
     * supported path.
     */
    private fun mixedCurrencyFailure(accountId: UUID, productId: String, currencies: List<String>) =
        IllegalStateException(
            "Refusing to capitalize a mixed-currency accrual set for account=$accountId product=$productId: " +
                "pending accruals are denominated in ${currencies.sorted()}. Interest must be capitalized per " +
                "(product, currency), but there is currently no operator or API path to split, reverse, or " +
                "otherwise resolve this set — see issue #1265. Manual intervention is required.",
        )

    /**
     * Capitalizes one claimed-or-claimable single-currency set (ADR-0033 §B/§D).
     *
     * Rounding happens exactly ONCE, here, and to the **currency's** scale — not scale 4. This is
     * the source: `Money` (and therefore ledger-service, which re-wraps every incoming line as
     * `Money.of(amount, currencyCode)`) rejects an amount whose scale exceeds the currency's minor
     * units, so a scale-4 gross 400s every single money-bearing capitalization at the boundary.
     * Daily accruals stay at scale 6 — `totalAccrued` below is the raw sum — because an accrual is a
     * running measurement, not money. The capitalization is the actual credit, so it is money, and
     * it is rounded here rather than at the port so the capitalization row and the GL carry the
     * identical figures; rounding at the adapter would leave the row and the journal up to 0.005
     * apart.
     *
     * Rounding gross and net independently is safe: [WithholdingTaxPolicy] assesses tax at scale 0
     * (whole CZK, DOWN), so `round(gross) == round(gross − tax) + tax` exactly and the
     * `gross = net + tax` invariant [CapitalizationPosting] enforces survives.
     */
    private fun capitalizeSet(
        accountId: UUID,
        productId: String,
        toDate: LocalDate,
        accruals: List<InterestAccrual>,
        alreadyClaimed: Boolean,
        synthetic: Boolean,
    ): Uni<InterestCapitalization> {
        // Normalized so a "czk"/"CZK" mix is one currency, not two.
        val currencies = accruals.map { it.currency.uppercase() }.distinct()
        if (currencies.size > 1) return Uni.createFrom().failure(mixedCurrencyFailure(accountId, productId, currencies))
        val ccy = CurrencyCode.of(currencies.single())
        val total = accruals.fold(BigDecimal.ZERO) { acc, a -> acc + a.accruedAmount }
        // Under `decision-mode: ir` the pinned revision's IR decides a fresh claim's gross (ADR-0352 §9, §10); a
        // retried claim replays the gross frozen with it, so the ledger key and the amount cannot drift apart.
        return irDecision.claimGross(accountId, productId, ccy, toDate, accruals, alreadyClaimed).flatMap { gross ->
            // Before the claim, so a refusal leaves every accrual ACCRUING and nothing to unwind.
            if (gross.signum() < 0) {
                return@flatMap Uni.createFrom().failure(
                    negativeGrossFailure(accountId, productId, toDate, gross, ccy.code),
                )
            }
            val periodFrom = accruals.minOf { it.accrualDate }
            val now = OffsetDateTime.now(clock)
            // ADR-0033: withhold at the credit (capitalization), crediting net; record the liability.
            // #1355: freeze the tax profile at claim time and replay it on retry (see [claimProfile]),
            // so the withholding row a retry commits matches the journal the ledger idempotently replays.
            claimProfile(accountId, accruals, alreadyClaimed).flatMap { profile ->
                val tax = WithholdingTaxPolicy.compute(gross, ccy.code, profile, toDate)
                val net = RoundingPolicy.LEDGER_POSTING.round(tax.netAmount, ccy)
                val cap = InterestCapitalization(
                    accountId = accountId,
                    productId = productId,
                    periodFrom = periodFrom,
                    periodTo = toDate,
                    totalAccrued = total,
                    capitalizedAmount = net,
                    grossAmount = gross,
                    taxAmount = tax.taxAmount,
                    netAmount = net,
                    currency = ccy.code,
                    createdAt = now,
                )
                val withholding = WithholdingTax(
                    capitalizationId = cap.id,
                    accountId = accountId,
                    periodFrom = periodFrom,
                    periodTo = toDate,
                    taxableBase = tax.taxableBase,
                    rate = tax.rate,
                    taxAmount = tax.taxAmount,
                    currency = ccy.code,
                    treatment = tax.treatment,
                    exemptCode = tax.exemptCode,
                    createdAt = now,
                )
                claim(accruals, toDate, alreadyClaimed, profile, gross, synthetic)
                    // Ledger SECOND, own rows THIRD (ADR-0033 §D) — see [postCreditLeg].
                    .flatMap { postCreditLeg(cap, ccy, synthetic) }
                    .flatMap { receipt ->
                        val postedCap = cap.copy(ledgerEntryId = receipt?.journalId)
                        // ONE transaction for the whole credit: capitalization + withholding + outbox
                        // event + the status-guarded CAPITALIZING -> CAPITALIZED flip. Previously these
                        // were four separate transactions, so a crash between them could commit the
                        // capitalization while leaving the accruals claimable — a retry then re-credited
                        // the customer AND re-booked the tax.
                        val event = withholdingRecordedEvent(postedCap, withholding)
                            .copy(synthetic = if (gross.signum() == 0) synthetic else receipt?.synthetic == true)
                        capitalizationRepo.saveWithOutbox(
                            postedCap,
                            withholding,
                            event,
                            accruals.map { it.id },
                            now,
                        )
                    }
            }
        }
    }

    /**
     * The tax profile to withhold against for this capitalization.
     *
     * On a fresh set it is resolved now and (via [claim]) frozen with the claim. On a retry
     * ([alreadyClaimed]) it is replayed from the snapshot frozen at claim time — NOT re-resolved —
     * so a profile change between the crashed attempt and the retry cannot make the withholding row
     * disagree with the journal the ledger idempotently replays (issue #1355). A claim already in
     * flight before the snapshot columns existed carries none; those fall back to a fresh resolve,
     * which is safe while resolution is constant.
     */
    private fun claimProfile(
        accountId: UUID,
        accruals: List<InterestAccrual>,
        alreadyClaimed: Boolean,
    ): Uni<TaxProfile> = if (alreadyClaimed) {
        accruals.firstNotNullOfOrNull { it.claimedTaxProfile }
            ?.let { Uni.createFrom().item(it) }
            ?: taxProfilePort.resolve(accountId)
    } else {
        taxProfilePort.resolve(accountId)
    }

    /**
     * Freezes the accrual set, the resolved tax [profile] and the decided [gross] for [toDate]; a set
     * recovered from a previous attempt is already frozen (committed by the interrupted attempt's claim).
     */
    private fun claim(
        accruals: List<InterestAccrual>,
        toDate: LocalDate,
        alreadyClaimed: Boolean,
        profile: TaxProfile,
        gross: BigDecimal,
        synthetic: Boolean,
    ): Uni<Unit> = if (alreadyClaimed) {
        Uni.createFrom().item(Unit)
    } else {
        accrualRepo.claimForCapitalization(accruals.map { it.id }, toDate, profile, gross, synthetic)
    }

    /**
     * Posts the ADR-0033 §D split to the ledger — DEBIT interest expense (gross), CREDIT the
     * customer's deposit-control pocket (net, sub-ledger = accountId), CREDIT withholding-tax
     * payable (tax) — **after** the accrual set is claimed and **before** the local write set
     * commits.
     *
     * Ordering is deliberate and mirrors `LendingService.accrueOne`'s post-then-mark. A crash
     * between the post and the commit leaves the accruals `CAPITALIZING`, so the retry re-derives
     * the SAME amounts from the SAME claimed set and replays the SAME business-derived idempotency
     * key (`CapitalizationJournalFactory.idempotencyKey` — account + product + period end, never
     * `cap.id`, which is a fresh UUID per attempt); the ledger collapses that onto the journal it
     * already booked. The result is exactly-once on money. The reverse order — commit, then post —
     * would strand a customer credit that exists in interest-service and nowhere in the GL, which
     * no retry can repair because the accruals are already `CAPITALIZED`.
     *
     * The REST call is intentionally OUTSIDE `saveWithOutbox`'s transaction: a network call inside
     * an open DB transaction holds a connection for the ledger's whole round-trip (and its retries),
     * and a ledger timeout would then be indistinguishable from a rolled-back write.
     *
     * A zero-gross period (a zero-balance account still runs the accrual pass) carries no money and
     * no tax: there is nothing to recognize, so no journal is posted — every leg would be zero and
     * the ledger requires ≥2 lines each with `amount > 0`. The capitalization row is still written,
     * which is what V6's partial unique index (`WHERE total_accrued <> 0`) already anticipates as
     * inert bookkeeping. Same branch as lending's zero-interest installment. A NEGATIVE gross is a
     * different matter entirely and never reaches here — [capitalizeSet] refuses it before the claim
     * (see [negativeGrossFailure]).
     */
    private fun postCreditLeg(
        cap: InterestCapitalization,
        ccy: CurrencyCode,
        synthetic: Boolean,
    ): Uni<CapitalizationReceipt?> {
        val gross = Money(cap.grossAmount, ccy)
        if (gross.isZero()) return Uni.createFrom().nullItem()
        return ledgerPostingPort.postWithReceipt(
            CapitalizationPosting(
                accountId = cap.accountId,
                productId = cap.productId,
                periodTo = cap.periodTo,
                gross = gross,
                tax = Money(cap.taxAmount, ccy),
                net = Money(cap.netAmount, ccy),
                synthetic = synthetic,
            ),
        )
    }

    /**
     * Builds the versioned `interest.withholding.recorded` outbox event (ADR-0033 §F).
     *
     * `occurredAt` is [WithholdingTax.createdAt] — the instant this withholding was decided and
     * recorded, stamped from the injected clock in the very transaction this event announces
     * (#8352). Two things about it are worth stating rather than leaving to a reader:
     *
     *  - It was already in hand and simply not projected. The payload's only temporal fields are
     *    `periodFrom`/`periodTo`, which are `LocalDate` ACCRUAL-PERIOD bounds, not an instant —
     *    so `AuditConsumer.eventTime` (which reads `occurredAt` and only `occurredAt`) found no
     *    event time and every audit row for a withholding decision recorded the audit consumer's
     *    ingest clock as the moment tax was withheld from a customer.
     *  - `.toInstant()` is load-bearing, not tidiness: `createdAt` is an `OffsetDateTime`, and
     *    while `Instant.parse` does accept a non-`Z` offset, the ISO-8601 form this service's
     *    `BANK_TIME`-zoned clock would render is not the one the rest of the fleet puts on the
     *    wire. Normalise once here rather than rely on the consumer's tolerance.
     *
     * Additive: every existing field keeps its name, place and form.
     */
    private fun withholdingRecordedEvent(cap: InterestCapitalization, withholding: WithholdingTax): OutboxMessage {
        val payload = "{\"schemaVersion\":1," +
            "\"capitalizationId\":\"${cap.id}\",\"withholdingId\":\"${withholding.id}\"," +
            "\"accountId\":\"${cap.accountId}\",\"productId\":\"${cap.productId}\"," +
            "\"periodFrom\":\"${cap.periodFrom}\",\"periodTo\":\"${cap.periodTo}\"," +
            "\"currency\":\"${cap.currency}\",\"grossAmount\":\"${cap.grossAmount}\"," +
            "\"taxableBase\":\"${withholding.taxableBase}\",\"rate\":\"${withholding.rate}\"," +
            "\"taxAmount\":\"${withholding.taxAmount}\",\"netAmount\":\"${cap.netAmount}\"," +
            "\"treatment\":\"${withholding.treatment}\",\"status\":\"${withholding.status}\"," +
            "\"occurredAt\":\"${withholding.createdAt.toInstant()}\"}"
        return OutboxMessage(
            eventId = UUID.randomUUID(),
            aggregateId = cap.id,
            eventType = "interest.withholding.recorded.v1",
            payload = payload,
        )
    }

    /**
     * Capitalizes every `(account, product)` with a pending `ACCRUING` set up to [toDate] — the
     * fleet-wide monthly run behind the capitalization scheduler (issue #999). Returns the number of
     * pairs actually capitalized.
     *
     * The work-list is discovered from the accrual table itself ([findAccountsWithPendingCapitalization]),
     * NOT by enumerating account-service: capitalization operates purely over already-persisted
     * accruals, so it needs no live balance and does not touch account-service.
     *
     * Per-pair resilience mirrors [accrueAll]: a mixed-currency wedge (#1265), an in-flight claim held
     * for a different period, a non-positive gross, or a lost race (another run already capitalized the
     * pair) collapses that one pair to a no-op (0) and is logged, never aborting the batch — one wedged
     * account must not stop every other account's monthly capitalization. Pairs are processed
     * sequentially (`concatenate`) to keep a bounded, polite load on the ledger.
     */
    /**
     * Completes every outstanding claim at **its own** frozen period, before the pending pass.
     *
     * [capitalize]'s KDoc says a claimed set "is always completable" and "nothing needs an operator".
     * That was true of the METHOD and false of the SYSTEM: the only automatic caller is
     * [capitalizeAll], which always passes *today*, so a claim frozen for any earlier period took the
     * [inFlightClaimFailure] branch on every subsequent tick — forever, behind a WARN. Sandbox had
     * 124 accruals across 7 pairs wedged that way since 2026-08-01, each tick refusing all 7 and
     * reporting "capitalized 0 pair(s)" as though there were simply no work (#10404).
     *
     * **Why completing the claim, and not releasing it.** Releasing a stale claim back to `ACCRUING`
     * and re-claiming it under a later period is the tempting "reclaim" shape and it is exactly the
     * double-credit [inFlightClaimFailure] exists to prevent: the ledger idempotency key is derived
     * from `(account, product, periodTo)`, so a later period mints a DIFFERENT key and the ledger
     * books a SECOND journal for accruals the first attempt may already have credited. Recovery must
     * therefore replay the original period, which is the one thing an operator was previously
     * required to know.
     *
     * **Idempotent by construction, not by convention.** The recovery path selects a claim's frozen
     * classification and [claimProfile] replays its frozen tax profile rather than re-resolving it.
     * An explicit retry is accepted only when its requested classification matches the claim. In
     * either path, the derived gross/net/tax — and hence the amount-blind idempotency key — are
     * bit-identical to the interrupted attempt's. The ledger collapses the replay onto the journal
     * it already booked, or books it now if the crash preceded the post.
     *
     * Recovery failures are logged at ERROR, not WARN: a claim that cannot be completed is money
     * frozen mid-credit, which is the state this whole method exists to make visible. The counts are
     * carried into the scheduler's summary line and folded into the value it reports, so the existing
     * `interest-capitalization` workflow-liveness gauge stops reading "succeeded, 0 pairs" over a
     * wedge — which is how this went unnoticed for seven weeks.
     */
    override fun recoverOutstandingClaims(): Uni<Int> = recoverOutstandingClaimsCounted().map { it.recovered }

    /** [recoverOutstandingClaims] with the claims that could NOT be completed counted. */
    private fun recoverOutstandingClaimsCounted(): Uni<RecoveryCount> =
        accrualRepo.findOutstandingCapitalizationClaims().flatMap { claims ->
            if (claims.isEmpty()) {
                // Report the zero explicitly: a gauge only ever written when something is wrong can
                // never say "this is fixed now", which is the state an alert needs in order to clear.
                capitalizationMetrics?.outstandingClaims(0)
                Uni.createFrom().item(RecoveryCount(0, 0, null))
            } else {
                log.warnf(
                    "capitalization recovery: %d outstanding claim(s) found; completing each at its claimed period",
                    claims.size,
                )
                capitalizationMetrics?.outstandingClaims(claims.size)
                Multi.createFrom().iterable(claims)
                    .onItem().transformToUniAndConcatenate { (accountId, productId, claimedPeriodTo) ->
                        capitalizeForRecovery(accountId, productId, claimedPeriodTo)
                            .map { RecoveryCount(1, 0, null) }
                            .onItem().invoke { _ ->
                                log.warnf(
                                    "capitalization recovery: completed stale claim account=%s product=%s period=%s",
                                    accountId,
                                    productId,
                                    claimedPeriodTo,
                                )
                                capitalizationMetrics?.claimRecovered()
                            }
                            .onFailure().invoke { e ->
                                log.errorf(
                                    e,
                                    "capitalization recovery FAILED account=%s product=%s period=%s: %s",
                                    accountId,
                                    productId,
                                    claimedPeriodTo,
                                    e.message,
                                )
                                when {
                                    e is CapitalizationClaimProvenanceException ->
                                        capitalizationMetrics?.claimRecoveryProvenanceBlocked()
                                    e.isLedgerRejection() -> capitalizationMetrics?.claimRecoveryRejected()
                                    else -> capitalizationMetrics?.claimRecoveryFailed()
                                }
                            }
                            .onFailure().recoverWithItem { e -> RecoveryCount.failed(accountId, productId, e) }
                    }
                    .collect().with(
                        java.util.stream.Collectors.reducing(RecoveryCount(0, 0, null)) { a, b ->
                            RecoveryCount(
                                a.recovered + b.recovered,
                                a.failed + b.failed,
                                a.firstFailure ?: b.firstFailure,
                            )
                        },
                    )
                    // Re-report AFTER the pass, not just before it. Setting the gauge only from the
                    // pre-recovery count leaves it pinned at the wedged value even once every claim
                    // is completed — an alert that can never clear, which is the same class of
                    // silent-wrongness this whole change exists to remove. What remains outstanding
                    // is what was found minus what was completed.
                    .onItem().invoke { counted ->
                        capitalizationMetrics?.outstandingClaims(claims.size - counted.recovered)
                    }
            }
        }

    override fun capitalizeAll(toDate: LocalDate): Uni<Int> = capitalizeAllWithOutcome(toDate).map { it.capitalized }

    override fun capitalizeAllWithOutcome(toDate: LocalDate): Uni<CapitalizationRunOutcome> =
        recoverOutstandingClaimsCounted().flatMap { recoveryCount ->
            accrualRepo.findAccountsWithPendingCapitalization(toDate).flatMap { pairs ->
                if (pairs.isEmpty()) {
                    Uni.createFrom().item(emptyList<PairResult>())
                } else {
                    Multi.createFrom().iterable(pairs)
                        .onItem().transformToUniAndConcatenate { (accountId, productId) ->
                            // Batch capitalization starts ordinary. A concurrent synthetic claim is
                            // refused by the expected-classification check instead of being relabeled.
                            capitalize(accountId, productId, toDate)
                                .map { PairResult(capitalized = true) }
                                .onFailure().recoverWithItem { e ->
                                    log.warnf(
                                        e,
                                        "capitalization skipped for account %s product %s up to %s: %s",
                                        accountId,
                                        productId,
                                        toDate,
                                        e.message,
                                    )
                                    classifyCapitalizationFailure(e)
                                }
                        }
                        .collect().asList()
                }
            }.map { results ->
                val refused = results.mapNotNull { it.closedDayReason }
                val failures = results.mapNotNull { it.failureReason }
                CapitalizationRunOutcome(
                    capitalized = recoveryCount.recovered + results.count { it.capitalized },
                    refusedClosedDay = refused.size,
                    refusalReason = refused.firstOrNull(),
                    // A stranded claim that could not be completed is money frozen mid-credit: a failed
                    // pair exactly like one that failed in the main loop.
                    failed = failures.size + recoveryCount.failed,
                    failureReason = failures.firstOrNull() ?: recoveryCount.firstFailure,
                    irRefused = results.count { it.irRefused },
                )
            }
        }

    /** Outcome of one claim-recovery pass. */
    private data class RecoveryCount(val recovered: Int, val failed: Int, val firstFailure: String?) {
        companion object {
            fun failed(accountId: UUID, productId: String, e: Throwable) = RecoveryCount(
                0,
                1,
                "claim recovery account=$accountId product=$productId: ${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    override fun listAllAccruals(): Uni<List<InterestAccrual>> = accrualRepo.findAll()

    override fun getAccruals(accountId: UUID, from: LocalDate?, to: LocalDate?): Uni<List<InterestAccrual>> =
        accrualRepo.findByAccountId(accountId, from, to)

    override fun getSummary(accountId: UUID, from: LocalDate, to: LocalDate): Uni<AccrualSummary> =
        accrualRepo.findByAccountId(accountId, from, to).map { accruals ->
            AccrualSummary(
                accountId = accountId,
                totalAccrued = accruals.fold(BigDecimal.ZERO) { acc, a -> acc + a.accruedAmount },
                currency = accruals.firstOrNull()?.currency ?: "EUR",
                fromDate = from,
                toDate = to,
                accrualCount = accruals.size,
            )
        }

    override fun getCapitalizations(accountId: UUID): Uni<List<InterestCapitalization>> =
        capitalizationRepo.findByAccountId(accountId)

    /**
     * Creates a rate config idempotently (ADR-0291, #8351): the natural key of one config is
     * (productId, accountId-or-null, currency, effectiveFrom), so a retried POST replays the
     * ORIGINAL row instead of minting a second active config that would silently shadow the first
     * in `findEffectiveRate`. A legitimate rate change carries a DIFFERENT effectiveFrom and is
     * therefore not a twin — it passes the check-first and persists normally. The check runs
     * BEFORE the insert so a replay never depends on the row still being resolvable as the
     * effective rate (a later config may have superseded it).
     *
     * Race backstops differ by scope: an account override is protected by `ux_rate_active_account`
     * (V11) — a concurrent first attempt loses on the constraint and recovers the winner below. A
     * product-wide default has NO DB backstop (adding one now would require deduplicating existing
     * production rows first — see the ADR), so two truly concurrent first inserts of a product
     * default can still both land; the check-first read collapses every REPLAY, which is the case
     * the endpoint actually sees (admin clients retry; they do not race themselves).
     */
    override fun createConfig(config: InterestRateConfig): Uni<InterestRateConfig> =
        validateIndexTerms(config) ?: createValidConfig(config)

    /**
     * ADR-0314 D5: an index and a spread describe a VARIABLE rate only, and only as a pair — a
     * spread with no index says nothing a repricer can use. The V17 CHECK constraint is the backstop;
     * this turns the same rule into a 400 instead of a 500 from the flush.
     */
    private fun validateIndexTerms(config: InterestRateConfig): Uni<InterestRateConfig>? {
        val hasIndex = config.rateIndex != null
        val hasSpread = config.spread != null
        val message = when {
            hasIndex != hasSpread -> "rateIndex and spread must be set together"
            hasIndex && config.rateType != InterestRateType.VARIABLE ->
                "rateIndex and spread apply to VARIABLE rates only"
            else -> return null
        }
        return Uni.createFrom().failure(IllegalArgumentException(message))
    }

    private fun createValidConfig(config: InterestRateConfig): Uni<InterestRateConfig> =
        configRepo.findActiveTwin(config.productId, config.accountId, config.currency, config.effectiveFrom)
            .flatMap { existing ->
                if (existing != null) {
                    Uni.createFrom().item(existing)
                } else {
                    val event = InterestRateChanged.outboxMessage(
                        config,
                        InterestRateChanged.Change.CREATED,
                        clock.instant(),
                    )
                    configRepo.saveWithOutbox(config, event).onFailure().recoverWithUni { e ->
                        // Only an account override can lose a unique race (ux_rate_active_account);
                        // the winner is whatever active override that account now has.
                        if (config.accountId == null || !e.isRateOverrideConflict()) {
                            Uni.createFrom().failure(e)
                        } else {
                            configRepo.findEffectiveRate(
                                config.accountId,
                                config.productId,
                                LocalDate.now(clock),
                                config.currency,
                            ).flatMap { winner ->
                                if (winner != null) Uni.createFrom().item(winner) else Uni.createFrom().failure(e)
                            }
                        }
                    }
                }
            }

    override fun getConfig(id: UUID): Uni<InterestRateConfig?> = configRepo.findById(id)
    override fun listConfigs(productId: String?): Uni<List<InterestRateConfig>> =
        if (productId != null) configRepo.findByProductId(productId) else configRepo.findAll()

    override fun effectiveRate(accountId: UUID, productId: String, date: LocalDate): Uni<InterestRateConfig?> =
        configRepo.findEffectiveRate(accountId, productId, date)

    override fun deactivateConfig(id: UUID): Uni<InterestRateConfig> = configRepo.findById(id).flatMap { config ->
        if (config == null) {
            Uni.createFrom().failure(IllegalArgumentException("Config not found"))
        } else {
            // ADR-0341: a catalog-sourced row is a cache of an immutable revision, never edited here.
            (revisionPins?.isCatalogSourced(id) ?: Uni.createFrom().item(false)).flatMap { catalogSourced ->
                if (catalogSourced) {
                    Uni.createFrom().failure<InterestRateConfig>(CatalogSourcedRateException(id))
                } else {
                    deactivateOperatorConfig(config)
                }
            }
        }
    }

    private fun deactivateOperatorConfig(config: InterestRateConfig): Uni<InterestRateConfig> {
        val deactivated = config.copy(active = false, updatedAt = OffsetDateTime.now(clock))
        return configRepo.updateWithOutbox(
            deactivated,
            InterestRateChanged.outboxMessage(deactivated, InterestRateChanged.Change.DEACTIVATED, clock.instant()),
        )
    }

    /**
     * True when the failure chain carries the unique violation of the V12 accrual natural-key
     * constraint. Hibernate Reactive adapts the Vert.x PgException into a plain [SQLException]
     * whose sqlState may or may not survive the adaptation, so the check accepts either the 23505
     * sqlState or the "(23505)" marker the server embeds in the message text — and ALWAYS requires
     * the constraint name, so an unrelated unique violation is never swallowed as a dedup replay
     * (same shape as NotificationConsumer.isDeduplicationConflict, #8953).
     */
    private fun Throwable.isAccrualConflict(): Boolean = isUniqueViolationOf(ACCRUAL_NATURAL_KEY_CONSTRAINT)

    /** Same chain walk for `ux_rate_active_account` (V11) — see [isAccrualConflict]. */
    private fun Throwable.isRateOverrideConflict(): Boolean = isUniqueViolationOf(RATE_ACTIVE_ACCOUNT_INDEX)

    private fun Throwable.isUniqueViolationOf(constraintName: String): Boolean = generateSequence(this) { it.cause }
        .filterIsInstance<SQLException>()
        .any {
            it.message?.contains(constraintName) == true &&
                (it.sqlState == SQLSTATE_UNIQUE_VIOLATION || it.message.orEmpty().contains("(23505)"))
        }

    private companion object {
        const val ACCRUAL_PAGE_SIZE = 100
        const val SQLSTATE_UNIQUE_VIOLATION = "23505"
        const val ACCRUAL_NATURAL_KEY_CONSTRAINT = "interest_accruals_account_date_product_currency_key"
        const val RATE_ACTIVE_ACCOUNT_INDEX = "ux_rate_active_account"
    }
}

private fun Throwable.isLedgerRejection(): Boolean =
    generateSequence(this) { it.cause.takeIf { c -> c !== it } }.any { it is LedgerPostingRejectedException }

internal class CapitalizationClaimProvenanceException :
    IllegalStateException("Capitalization claim has no consistent frozen classification; reconcile it before replay")

internal class CapitalizationClaimClassificationConflictException :
    IllegalStateException(
        "Capitalization retry classification conflicts with its frozen claim; reconcile before replay",
    )

private fun List<InterestAccrual>.claimSynthetic(): Boolean =
    map { it.claimedSynthetic }.distinct().singleOrNull() ?: throw CapitalizationClaimProvenanceException()

/**
 * A negative gross is refused outright, and nothing is claimed, posted or committed.
 *
 * It is reachable: `interest_rate_configs.annual_rate` has no CHECK and `createConfig` does not
 * validate, so a negative rate accrues negative interest. The old code *skipped the ledger* for
 * a non-positive gross, which committed a capitalization row saying the customer had been
 * charged while the GL recorded nothing at all — the exact interest-service-vs-GL divergence
 * this class now exists to prevent. Its KDoc cited V6's `WHERE total_accrued <> 0` as authority,
 * but V6 excludes only ZERO: it treats a negative capitalization as money-bearing and constrains
 * it. A negative credit would be `Dr 2100 / Cr 401x` — a debit of the customer's pocket — which
 * nothing in this service builds and which is a product decision, not a rounding detail.
 */
private fun negativeGrossFailure(
    accountId: UUID,
    productId: String,
    toDate: LocalDate,
    gross: BigDecimal,
    currency: String,
) = IllegalStateException(
    "Refusing to capitalize a NEGATIVE gross for account=$accountId product=$productId " +
        "periodTo=$toDate: gross=$gross $currency. Charging a customer via the interest " +
        "capitalization path is not modelled (it would reverse the ADR-0033 §D split to " +
        "Dr deposit-control / Cr interest-expense); nothing is credited, nothing is withheld " +
        "and the accruals stay ACCRUING. Check interest_rate_configs.annual_rate for this " +
        "product — a negative rate is accepted by createConfig today.",
)

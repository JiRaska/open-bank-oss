// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing

import com.openbank.billing.application.port.out.AccountBilling
import com.openbank.billing.application.port.out.AccountContextPort
import com.openbank.billing.application.port.out.AccountingClassSource
import com.openbank.billing.application.usecase.FeeAssessmentService
import com.openbank.billing.application.usecase.IrFeeOutcome
import com.openbank.billing.application.usecase.ProductIrFeeDecision
import com.openbank.billing.application.usecase.ProductIrFeeRefusedException
import com.openbank.billing.domain.BillableFee
import com.openbank.libs.product.FeeContext
import com.openbank.libs.product.WaiveReason
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

/**
 * Unit coverage for the fee assessment use case (ADR-0143 phase 2b), against in-memory fakes.
 * The shared waiver engine itself is tested in openbank-libs; here we assert the billing
 * orchestration: per-fee idempotency keys, waiver/charge mapping, and the fail-closed skip.
 */
class FeeAssessmentServiceTest {

    private val pins = InMemoryPins()
    private val meters = SimpleMeterRegistry()

    private fun accounts(billing: AccountBilling?) = object : AccountContextPort {
        override suspend fun resolve(accountId: String, currency: String): AccountBilling? = billing
    }

    private fun service(
        billing: AccountBilling?,
        fees: List<BillableFee>,
        revisions: FakeRevisions = FakeRevisions(fees),
    ) = FeeAssessmentService(accounts(billing), revisions, pins, meters)

    @Suppress("TooGenericExceptionThrown")
    private fun serviceWithUnreachableCatalog(billing: AccountBilling?) = FeeAssessmentService(
        accounts(billing),
        FakeRevisions(emptyList(), failure = RuntimeException("product-catalog unreachable")),
        pins,
        meters,
    )

    private fun fee(
        id: String,
        amount: String,
        currency: String = "CZK",
        waivable: Boolean = false,
        condition: String? = null,
    ) = BillableFee(id, "Fee $id", "MONTHLY", BigDecimal(amount), currency, waivable, condition)

    @Test
    fun `multiple fees get distinct idempotency keys — no collapse (ADR-0143)`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(balance = BigDecimal("100"), currency = "CZK"), OPENED)
        val a = service(billing, listOf(fee("f1", "5"), fee("f2", "3"))).assess("cyc1", "acc1", "CZK")
        val keys = a.journalCommands().map { it.idempotencyKey }
        assertThat(keys).containsExactly("fee-cyc1-acc1-f1-CZK", "fee-cyc1-acc1-f2-CZK")
        assertThat(keys.toSet()).hasSize(2)
    }

    @Test
    fun `a satisfied waiver waives to zero and posts no journal`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(balance = BigDecimal("60000"), currency = "EUR"), OPENED)
        val a = service(
            billing,
            listOf(fee("f1", "5", currency = "EUR", waivable = true, condition = "Balance > 50 000 EUR")),
        ).assess("c", "acc", "EUR")
        assertThat(a.assessedFees.single().waived).isTrue()
        assertThat(a.assessedFees.single().reason).isEqualTo(WaiveReason.WAIVED_BY_CONDITION)
        assertThat(a.journalCommands()).isEmpty()
    }

    @Test
    fun `a non-waivable fee is always charged`(): Unit = runBlocking {
        val billing = AccountBilling("p", FeeContext(currency = "CZK"), OPENED)
        val a = service(billing, listOf(fee("f1", "9"))).assess("c", "acc", "CZK")
        assertThat(a.assessedFees.single().reason).isEqualTo(WaiveReason.NOT_WAIVABLE)
        assertThat(a.journalCommands().single().amount).isEqualByComparingTo("9")
    }

    @Test
    fun `a EUR fee is assessed and charged in EUR, the ledger books it on its own fee-income account`(): Unit =
        runBlocking {
            val billing = AccountBilling("prod-1", FeeContext(currency = "EUR"), OPENED)
            val a = service(billing, listOf(fee("f1", "12.50", currency = "EUR"))).assess("c", "acc", "EUR")
            assertThat(a.skipped).isFalse()
            val cmd = a.journalCommands().single()
            assertThat(cmd.currency).isEqualTo("EUR")
            assertThat(cmd.amount).isEqualByComparingTo("12.50")
            assertThat(skipCount("FEE_INCOME_CURRENCY_UNMAPPED")).isZero()
        }

    @Test
    fun `a currency the ledger has no fee-income account for is a counted skip, never a zero charge`(): Unit =
        runBlocking {
            val billing = AccountBilling("prod-1", FeeContext(currency = "CHF"), OPENED)
            val revisions = FakeRevisions(listOf(fee("f1", "7", currency = "CHF")))
            val a = service(billing, emptyList(), revisions).assess("c", "acc", "CHF")
            assertThat(a.skipped).isTrue()
            assertThat(a.skipReason).isEqualTo("FEE_INCOME_CURRENCY_UNMAPPED")
            assertThat(a.assessedFees).isEmpty()
            assertThat(a.journalCommands()).isEmpty()
            assertThat(skipCount("FEE_INCOME_CURRENCY_UNMAPPED")).isEqualTo(1.0)
            // refused before anything is pinned or read: nothing is half-done for a currency we cannot book
            assertThat(pins.pins).isEmpty()
            assertThat(revisions.termsReads).isEmpty()
        }

    @Test
    fun `unresolved account context skips the assessment and charges nothing`(): Unit = runBlocking {
        val a = service(null, emptyList()).assess("c", "acc", "CZK")
        assertThat(a.skipped).isTrue()
        assertThat(a.skipReason).isEqualTo("ACCOUNT_CONTEXT_UNRESOLVED")
        assertThat(a.assessedFees).isEmpty()
        assertThat(a.journalCommands()).isEmpty()
    }

    @Test
    fun `an unreachable product catalog skips the assessment and charges nothing`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        val a = serviceWithUnreachableCatalog(billing).assess("c", "acc", "CZK")
        assertThat(a.skipped).isTrue()
        assertThat(a.skipReason).isEqualTo("PRODUCT_CATALOG_UNREACHABLE")
        assertThat(a.assessedFees).isEmpty()
        assertThat(a.journalCommands()).isEmpty()
    }

    @Test
    fun `the first assessment pins the published revision and prices the fee from it`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        val revisions = FakeRevisions(listOf(fee("f1", "5")))
        val a = service(billing, emptyList(), revisions).assess("c", "acc", "CZK")

        assertThat(pins.pins).containsEntry("acc", FakeRevisions.PUBLISHED_ID)
        assertThat(revisions.termsReads).containsExactly(FakeRevisions.PUBLISHED_ID)
        val fee = a.assessedFees.single()
        assertThat(fee.productRevisionId).isEqualTo(FakeRevisions.PUBLISHED_ID)
        assertThat(fee.accountingClass).isEqualTo("CUSTOMER_DEPOSIT_DEMAND")
        assertThat(a.journalCommands().single().accountingClass).isEqualTo("CUSTOMER_DEPOSIT_DEMAND")
    }

    @Test
    fun `a pinned account keeps its revision when the product is later re-published`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        pins.pins["acc"] = FakeRevisions.PUBLISHED_ID
        val revisions = FakeRevisions(listOf(fee("f1", "5")), published = FakeRevisions.OTHER_ID)

        val a = service(billing, emptyList(), revisions).assess("c", "acc", "CZK")

        // Terms come from the pinned revision, never from "the product as currently published".
        assertThat(revisions.termsReads).containsExactly(FakeRevisions.PUBLISHED_ID)
        assertThat(a.assessedFees.single().productRevisionId).isEqualTo(FakeRevisions.PUBLISHED_ID)
        assertThat(pins.pins["acc"]).isEqualTo(FakeRevisions.PUBLISHED_ID)
    }

    @Test
    fun `a product with no published revision is skipped and nothing is pinned`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        val a = service(billing, emptyList(), FakeRevisions(listOf(fee("f1", "5")), published = null))
            .assess("c", "acc", "CZK")

        assertThat(a.skipped).isTrue()
        assertThat(a.skipReason).isEqualTo("PRODUCT_REVISION_UNRESOLVED")
        assertThat(a.journalCommands()).isEmpty()
        assertThat(pins.pins).isEmpty()
    }

    @Test
    fun `a revision with no accounting class is skipped, never posted to a guessed account`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        val revisions = FakeRevisions(
            listOf(fee("f1", "5")),
            accountingClass = null,
            source = AccountingClassSource.NONE,
        )
        val a = service(billing, emptyList(), revisions).assess("c", "acc", "CZK")

        assertThat(a.skipped).isTrue()
        assertThat(a.skipReason).isEqualTo("ACCOUNTING_CLASS_UNRESOLVED")
        assertThat(a.journalCommands()).isEmpty()
        assertThat(skipCount("ACCOUNTING_CLASS_UNRESOLVED")).isEqualTo(1.0)
    }

    @Test
    fun `a class derived from a legacy product type still assesses`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        val revisions = FakeRevisions(
            listOf(fee("f1", "5")),
            accountingClass = "CUSTOMER_DEPOSIT_SAVINGS",
            source = AccountingClassSource.DERIVED_FROM_LEGACY_PRODUCT_TYPE,
        )
        val a = service(billing, emptyList(), revisions).assess("c", "acc", "CZK")
        assertThat(a.skipped).isFalse()
        assertThat(a.journalCommands().single().accountingClass).isEqualTo("CUSTOMER_DEPOSIT_SAVINGS")
    }

    private fun skipCount(reason: String) =
        meters.counter("openbank.billing.assessment.skipped", "reason", reason).count()

    @Test
    fun `a fee-bearing product with no fee in the account currency is skipped, never a zero-fee assessment`(): Unit =
        runBlocking {
            val billing = AccountBilling("prod-1", FeeContext(currency = "EUR"), OPENED)
            // The revision prices a fee in CZK only; the account is in EUR.
            val revisions = FakeRevisions(listOf(fee("f1", "5", currency = "CZK")))
            val a = service(billing, emptyList(), revisions).assess("c", "acc", "EUR")

            assertThat(a.skipped).isTrue()
            assertThat(a.skipReason).isEqualTo("FEE_COMPONENT_UNRESOLVED")
            assertThat(a.assessedFees).isEmpty()
            assertThat(a.journalCommands()).isEmpty()
            assertThat(skipCount("FEE_COMPONENT_UNRESOLVED")).isEqualTo(1.0)
        }

    @Test
    fun `a fee-bearing revision whose components are all unusable is skipped too`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        // No usable component at all (e.g. only a percentage fee), but the revision does declare fees.
        val revisions = FakeRevisions(emptyList(), feeBearing = true)
        val a = service(billing, emptyList(), revisions).assess("c", "acc", "CZK")
        assertThat(a.skipped).isTrue()
        assertThat(a.skipReason).isEqualTo("FEE_COMPONENT_UNRESOLVED")
    }

    @Test
    fun `a product that genuinely declares no fee assesses to zero fees and is not skipped`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)
        val a = service(billing, emptyList(), FakeRevisions(emptyList())).assess("c", "acc", "CZK")
        assertThat(a.skipped).isFalse()
        assertThat(a.assessedFees).isEmpty()
        assertThat(skipCount("FEE_COMPONENT_UNRESOLVED")).isEqualTo(0.0)
    }

    @Test
    fun `the pin is resolved as of the account's opening, so a later republication does not reprice it`(): Unit =
        runBlocking {
            val opened = Instant.parse("2026-03-01T00:00:00Z")
            val republished = Instant.parse("2026-06-01T00:00:00Z")
            val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), opened)
            val revisions = FakeRevisions(
                listOf(fee("f1", "5")),
                history = listOf(
                    Instant.parse("2026-01-01T00:00:00Z") to FakeRevisions.PUBLISHED_ID,
                    republished to FakeRevisions.OTHER_ID,
                ),
            )
            // Billing sees the account for the first time AFTER the republication.
            val a = service(billing, emptyList(), revisions).assess("c", "acc", "CZK")

            assertThat(revisions.lookups).containsExactly(opened)
            assertThat(pins.pins).containsEntry("acc", FakeRevisions.PUBLISHED_ID)
            assertThat(a.assessedFees.single().productRevisionId).isEqualTo(FakeRevisions.PUBLISHED_ID)
        }

    @Test
    fun `an account opened after the republication is priced by the new revision`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), Instant.parse("2026-07-01T00:00:00Z"))
        val revisions = FakeRevisions(
            listOf(fee("f1", "5")),
            history = listOf(
                Instant.parse("2026-01-01T00:00:00Z") to FakeRevisions.PUBLISHED_ID,
                Instant.parse("2026-06-01T00:00:00Z") to FakeRevisions.OTHER_ID,
            ),
        )
        service(billing, emptyList(), revisions).assess("c", "acc", "CZK")
        assertThat(pins.pins).containsEntry("acc", FakeRevisions.OTHER_ID)
    }

    @Test
    fun `an account whose opening is unknown is skipped rather than pinned to today's terms`(): Unit = runBlocking {
        val billing = AccountBilling("prod-1", FeeContext(currency = "CZK"), openedAt = null)
        val a = service(billing, emptyList(), FakeRevisions(listOf(fee("f1", "5")))).assess("c", "acc", "CZK")
        assertThat(a.skipped).isTrue()
        assertThat(a.skipReason).isEqualTo("ACCOUNT_OPENING_UNKNOWN")
        assertThat(pins.pins).isEmpty()
        assertThat(skipCount("ACCOUNT_OPENING_UNKNOWN")).isEqualTo(1.0)
    }

    private fun billing() = AccountBilling("prod-1", FeeContext(currency = "CZK"), OPENED)

    private fun serviceWith(revisions: FakeRevisions, pins: InMemoryPins = this.pins) =
        FeeAssessmentService(accounts(billing()), revisions, pins, meters)

    @Test
    fun `a pin-store failure on write is its own skip, not a catalog outage`(): Unit = runBlocking {
        val failing = InMemoryPins(pinFailure = IllegalStateException("db down"))
        val a = serviceWith(FakeRevisions(listOf(fee("f1", "5"))), failing).assess("c", "acc", "CZK")
        assertThat(a.skipReason).isEqualTo("REVISION_PIN_STORE_UNAVAILABLE")
        assertThat(skipCount("PRODUCT_CATALOG_UNREACHABLE")).isEqualTo(0.0)
    }

    @Test
    fun `a pin-store failure on read is its own skip, not a catalog outage`(): Unit = runBlocking {
        val failing = InMemoryPins(findFailure = IllegalStateException("db down"))
        val a = serviceWith(FakeRevisions(listOf(fee("f1", "5"))), failing).assess("c", "acc", "CZK")
        assertThat(a.skipReason).isEqualTo("REVISION_PIN_STORE_UNAVAILABLE")
    }

    @Test
    fun `an unreadable embedded document is its own skip, not a catalog outage`(): Unit = runBlocking {
        val revisions = FakeRevisions(
            listOf(fee("f1", "5")),
            termsFailure = com.openbank.billing.application.port.out.RevisionTermsUnreadableException(
                "bad document",
                IllegalArgumentException("x"),
            ),
        )
        val a = serviceWith(revisions).assess("c", "acc", "CZK")
        assertThat(a.skipReason).isEqualTo("LEGACY_DOCUMENT_UNREADABLE")
        assertThat(skipCount("PRODUCT_CATALOG_UNREACHABLE")).isEqualTo(0.0)
    }

    @Test
    fun `a catalog failure on the lookup or the terms read is still the catalog outage`(): Unit = runBlocking {
        val lookup = serviceWith(FakeRevisions(emptyList(), failure = RuntimeException("503"))).assess("c", "a1", "CZK")
        val terms = serviceWith(FakeRevisions(listOf(fee("f1", "5")), termsFailure = RuntimeException("503")))
            .assess("c", "a2", "CZK")
        assertThat(lookup.skipReason).isEqualTo("PRODUCT_CATALOG_UNREACHABLE")
        assertThat(terms.skipReason).isEqualTo("PRODUCT_CATALOG_UNREACHABLE")
    }

    @Test
    fun `a cancelled coroutine is never turned into a skip`() {
        listOf(
            serviceWith(FakeRevisions(emptyList(), failure = kotlinx.coroutines.CancellationException("cancelled"))),
            serviceWith(
                FakeRevisions(listOf(fee("f1", "5")), termsFailure = kotlinx.coroutines.CancellationException("c")),
            ),
            serviceWith(
                FakeRevisions(listOf(fee("f1", "5"))),
                InMemoryPins(pinFailure = kotlinx.coroutines.CancellationException("c")),
            ),
            serviceWith(
                FakeRevisions(listOf(fee("f1", "5"))),
                InMemoryPins(findFailure = kotlinx.coroutines.CancellationException("c")),
            ),
        ).forEach {
            org.assertj.core.api.Assertions.assertThatThrownBy { runBlocking { it.assess("c", "acc", "CZK") } }
                .isInstanceOf(kotlinx.coroutines.CancellationException::class.java)
        }
    }

    @Test
    fun `every assessment that charges less than the product declares is counted, not only the first read`(): Unit =
        runBlocking {
            val revisions = FakeRevisions(listOf(fee("f1", "5")), dropped = 1)
            val service = serviceWith(revisions)
            service.assess("c", "acc-1", "CZK")
            service.assess("c", "acc-2", "CZK")
            assertThat(meters.counter("openbank.billing.assessment.dropped_components").count()).isEqualTo(2.0)
            // and an assessment with nothing dropped does not count
            serviceWith(FakeRevisions(listOf(fee("f1", "5")))).assess("c", "acc-3", "CZK")
            assertThat(meters.counter("openbank.billing.assessment.dropped_components").count()).isEqualTo(2.0)
        }

    @Test
    fun `amounts with no fee identity charge nothing but every such assessment is counted`(): Unit = runBlocking {
        val service = serviceWith(FakeRevisions(emptyList(), noIdentity = 2))
        val a = service.assess("c", "acc-1", "CZK")
        service.assess("c", "acc-2", "CZK")
        assertThat(a.skipped).isFalse()
        assertThat(a.assessedFees).isEmpty()
        assertThat(meters.counter("openbank.billing.assessment.no_fee_identity").count()).isEqualTo(2.0)
        // a revision without such components does not count
        serviceWith(FakeRevisions(listOf(fee("f1", "5")))).assess("c", "acc-3", "CZK")
        assertThat(meters.counter("openbank.billing.assessment.no_fee_identity").count()).isEqualTo(2.0)
    }

    @Test
    fun `assessment captures its own clock and actual opening without guessing a manual trigger`(): Unit = runBlocking {
        val account = billing()
        val at = java.time.Instant.parse("2026-05-01T23:30:00Z")
        val clock = java.time.Clock.fixed(at, java.time.ZoneId.of("Europe/Prague"))
        val assessed = FeeAssessmentService(
            accounts(account),
            FakeRevisions(listOf(fee("f1", "5"))),
            pins,
            meters,
            clock,
        )
        val monthly = assessed.assess("2026-05", "acc-clock-monthly", "CZK", "MONTHLY").shadowInput!!
        assertThat(monthly.evaluatedAt).isEqualTo(at)
        assertThat(monthly.evaluationZone).isEqualTo("Europe/Prague")
        assertThat(monthly.openedAt).isEqualTo(account.openedAt)
        assertThat(monthly.scheduledCadence).isEqualTo("MONTHLY")
        assertThat(monthly.scheduledTrigger).isNull()
        val manual = assessed.assess("2026-05", "acc-clock-manual", "CZK").shadowInput!!
        assertThat(manual.scheduledCadence).isNull()
        assertThat(manual.scheduledTrigger).isNull()
    }

    @Test
    fun `under the IR switch the IR's charge replaces the waiver engine's, and the shadow keeps legacy`(): Unit =
        runBlocking {
            val billing = AccountBilling("p", FeeContext(currency = "CZK"), OPENED)
            val ir = ProductIrFeeDecision {
                IrFeeOutcome.Decided(
                    "CA",
                    mapOf(
                        "f1" to BigDecimal("7.00"),
                        "f2" to BigDecimal.ZERO,
                    ),
                )
            }
            val a = FeeAssessmentService(
                accounts(billing),
                FakeRevisions(listOf(fee("f1", "5"), fee("f2", "3", waivable = true))),
                pins,
                meters,
                irDecision = ir,
            ).assess("c", "acc", "CZK")
            assertThat(a.skipped).isFalse()
            assertThat(a.assessedFees.map { it.feeId to it.chargedAmount })
                .containsExactly("f1" to BigDecimal("7.00"), "f2" to BigDecimal.ZERO)
            assertThat(a.assessedFees.single { it.feeId == "f2" }.waived).isTrue()
            assertThat(a.journalCommands().map { it.idempotencyKey }).containsExactly("fee-c-acc-f1-CZK")
            // The asynchronous shadow keeps measuring the retired path against the IR.
            assertThat(a.shadowInput!!.legacyFees.map { it.chargedAmount })
                .containsExactly(BigDecimal("5"), BigDecimal("3"))
        }

    private fun irService(outcome: IrFeeOutcome) = FeeAssessmentService(
        accounts(AccountBilling("p", FeeContext(currency = "CZK"), OPENED)),
        FakeRevisions(listOf(fee("f1", "5"))),
        pins,
        meters,
        irDecision = { outcome },
    )

    private fun irRefusedCount(reason: String) =
        meters.find("openbank.billing.assessment.ir_refused").tag("reason", reason).counter()?.count() ?: 0.0

    @Test
    fun `a transient IR refusal throws, unpersisted and counted, so the next run decides it again`(): Unit =
        runBlocking {
            val thrown = runCatching {
                irService(IrFeeOutcome.Refused("PRODUCT_IR_VERIFIER_UNAVAILABLE", retry = true))
                    .assess("c", "acc", "CZK", scheduledCadence = "MONTHLY")
            }.exceptionOrNull()
            assertThat((thrown as ProductIrFeeRefusedException).reason).isEqualTo("PRODUCT_IR_VERIFIER_UNAVAILABLE")
            assertThat(irRefusedCount("PRODUCT_IR_VERIFIER_UNAVAILABLE")).isEqualTo(1.0)
            assertThat(skipCount("PRODUCT_IR_VERIFIER_UNAVAILABLE")).isZero()
        }

    @Test
    fun `a manual post with no cadence throws even for a persistent refusal, so it never sticks a skip`(): Unit =
        runBlocking {
            val thrown = runCatching {
                irService(IrFeeOutcome.Refused("PRODUCT_IR_INPUT_UNKNOWN")).assess("c", "acc", "CZK")
            }.exceptionOrNull()
            assertThat(thrown).isInstanceOf(ProductIrFeeRefusedException::class.java)
            assertThat(skipCount("PRODUCT_IR_INPUT_UNKNOWN")).isZero()
        }

    @Test
    fun `an integrity, evaluation or input refusal on a scheduled run throws, never a persisted skip`(): Unit =
        runBlocking {
            for (reason in listOf(
                "PRODUCT_IR_VERIFICATION_FAILED",
                "PRODUCT_IR_VERIFICATION_DISABLED",
                "PRODUCT_IR_IR_EVALUATION_FAILED",
            )) {
                val thrown = runCatching {
                    irService(IrFeeOutcome.Refused(reason)).assess("c", "acc", "CZK", scheduledCadence = "MONTHLY")
                }.exceptionOrNull()
                assertThat(thrown).withFailMessage(reason).isInstanceOf(ProductIrFeeRefusedException::class.java)
                assertThat(skipCount(reason)).withFailMessage(reason).isZero()
            }
        }

    @Test
    fun `a persistent IR refusal on a scheduled run is a counted skip with no shadow input, never legacy`(): Unit =
        runBlocking {
            for (reason in listOf("PRODUCT_IR_NO_IR", "PRODUCT_IR_INPUT_UNKNOWN")) {
                val s = irService(IrFeeOutcome.Refused(reason)).assess("c", "acc", "CZK", scheduledCadence = "MONTHLY")
                assertThat(s.skipReason).withFailMessage(reason).isEqualTo(reason)
                assertThat(skipCount(reason)).withFailMessage(reason).isEqualTo(1.0)
            }
            val a = irService(IrFeeOutcome.Refused("PRODUCT_IR_RULE_UNMAPPED"))
                .assess("c", "acc", "CZK", scheduledCadence = "MONTHLY")
            assertThat(a.skipped).isTrue()
            assertThat(a.skipReason).isEqualTo("PRODUCT_IR_RULE_UNMAPPED")
            assertThat(a.shadowInput).isNull()
            assertThat(a.journalCommands()).isEmpty()
            assertThat(skipCount("PRODUCT_IR_RULE_UNMAPPED")).isEqualTo(1.0)
        }

    @Test
    fun `an IR zero on a fee the catalog says is not waivable is a counted skip, not a silent zero`(): Unit =
        runBlocking {
            val a = irService(IrFeeOutcome.Decided("P", mapOf("f1" to BigDecimal.ZERO)))
                .assess("c", "acc", "CZK", scheduledCadence = "MONTHLY")
            assertThat(a.skipReason).isEqualTo("PRODUCT_IR_NONWAIVABLE_ZERO")
            assertThat(a.journalCommands()).isEmpty()
            assertThat(meters.find("openbank.billing.assessment.ir_decided").counter()).isNull()
        }
}

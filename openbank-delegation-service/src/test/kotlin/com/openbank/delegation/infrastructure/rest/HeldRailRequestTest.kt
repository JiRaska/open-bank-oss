// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import com.openbank.delegation.domain.model.ApprovalKind
import com.openbank.delegation.domain.model.SigningAmount
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/** A held instruction and the request its rail will receive must state the same payment. */
class HeldRailRequestTest {
    private class Case(
        val kind: ApprovalKind,
        val amount: SigningAmount?,
        val payload: Map<String, Any?>,
        val request: Map<String, Any?>,
    ) {
        fun check(request: Map<String, Any?>? = this.request, payload: Map<String, Any?> = this.payload) =
            HeldRailRequest.requireMatches(kind, payload + ("railRequest" to request), amount)

        /** The message names the check that refused, so a case cannot pass because of another one. */
        fun refused(why: String, request: Map<String, Any?>?, payload: Map<String, Any?> = this.payload) {
            assertThatThrownBy { check(request, payload) }.`as`("$request")
                .isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(why)
        }
    }

    private fun case(rail: String) = CASES.getValue(rail)

    @Test
    fun `every rail accepts a request that states the held instruction`() {
        assertThat(CASES).hasSize(6)
        CASES.forEach { (rail, case) -> assertThatCode { case.check() }.`as`(rail).doesNotThrowAnyException() }
    }

    @Test
    fun `another debit account is refused on every rail`() {
        CASES.values.forEach { case ->
            val field = case.request.entries.first { it.value == ACCOUNT }.key
            listOf(OTHER_ACCOUNT, "not-an-account", null).forEach {
                case.refused("debit account", case.request + (field to it))
            }
        }
    }

    @Test
    fun `another amount is refused, in decimals and in minor units`() {
        listOf("DOMESTIC", "SEPA", "SEPA_INSTANT").forEach { rail ->
            listOf("120.51", "abc", "1".repeat(41), null).forEach {
                case(rail).refused("amount", case(rail).request + ("amount" to it))
            }
        }
        listOf("SWIFT", "STANDING_ORDER").forEach { rail ->
            listOf(12051, "120.50", null).forEach {
                case(rail).refused("amount", case(rail).request + ("amountMinorUnits" to it))
            }
        }
    }

    @Test
    fun `another currency is refused on every rail with an amount`() {
        CASES.values.filter { it.amount != null }.forEach { case ->
            listOf("USD", null).forEach { case.refused("currency", case.request + ("currency" to it)) }
        }
    }

    @Test
    fun `another creditor is refused on every rail`() {
        mapOf(
            "DOMESTIC" to "creditorAccountNumber",
            "SEPA" to "creditorIban",
            "SEPA_INSTANT" to "creditorIban",
            "SWIFT" to "beneficiaryAccount",
            "STANDING_ORDER" to "creditorIban",
            "SDD_MANDATE" to "creditorIdentifier",
        ).forEach { (rail, field) ->
            listOf("1000000005", null).forEach {
                case(rail).refused("creditor", case(rail).request + (field to it))
            }
        }
        case("DOMESTIC").refused("creditor", case("DOMESTIC").request + ("creditorBankCode" to "0100"))
    }

    @Test
    fun `another mandate reference is refused`() {
        case("SDD_MANDATE").refused("mandate reference", case("SDD_MANDATE").request + ("umr" to "UMR-2"))
    }

    @Test
    fun `an unknown rail, a rail of another kind and a missing request are refused`() {
        val sepa = case("SEPA")
        listOf("SEPA_B2B", "sepa", "STANDING_ORDER", null).forEach {
            sepa.refused("payload.rail is not", sepa.request, sepa.payload + ("rail" to it))
        }
        sepa.refused("must be an object", null)
    }

    private companion object {
        const val ACCOUNT = "3f0c0f5e-6a1c-4f0e-9d0a-6f4f0f6f2a11"
        const val OTHER_ACCOUNT = "9b1d7a42-0c55-4d6e-8a37-2f1f7f0b4c22"
        const val IBAN = "DE89370400440532013000"

        fun euros() = SigningAmount(BigDecimal("120.50"), "EUR")
        fun payload(rail: String, creditor: String = IBAN) =
            mapOf("rail" to rail, "debtorAccountId" to ACCOUNT, "creditorIban" to creditor)

        val CASES = mapOf(
            "DOMESTIC" to Case(
                ApprovalKind.PAYMENT,
                SigningAmount(BigDecimal("120.50"), "CZK"),
                payload("DOMESTIC", "CZ6508000000192000145399"),
                mapOf(
                    "debtorAccountId" to ACCOUNT,
                    "creditorAccountNumber" to "19-2000145399",
                    "creditorBankCode" to "0800",
                    "amount" to "120.5",
                    "currency" to "CZK",
                ),
            ),
            "SEPA" to Case(ApprovalKind.PAYMENT, euros(), payload("SEPA"), sepaRequest()),
            "SEPA_INSTANT" to Case(ApprovalKind.PAYMENT, euros(), payload("SEPA_INSTANT"), sepaRequest()),
            "SWIFT" to Case(
                ApprovalKind.PAYMENT,
                euros(),
                payload("SWIFT"),
                mapOf(
                    "orderingCustomerAccountId" to ACCOUNT,
                    "beneficiaryAccount" to IBAN,
                    "amountMinorUnits" to 12050,
                    "currency" to "EUR",
                ),
            ),
            "STANDING_ORDER" to Case(
                ApprovalKind.STANDING_ORDER,
                euros(),
                payload("STANDING_ORDER"),
                mapOf(
                    "debitAccountId" to ACCOUNT,
                    "creditorIban" to IBAN,
                    "amountMinorUnits" to 12050,
                    "currency" to "EUR",
                ),
            ),
            "SDD_MANDATE" to Case(
                ApprovalKind.SDD_MANDATE,
                null,
                mapOf(
                    "rail" to "SDD_MANDATE",
                    "debtorAccountId" to ACCOUNT,
                    "creditorIdentifier" to "CZ12ZZZ12345678",
                    "mandateReference" to "UMR-1",
                ),
                mapOf("accountId" to ACCOUNT, "creditorIdentifier" to "CZ12ZZZ12345678", "umr" to "UMR-1"),
            ),
        )

        fun sepaRequest() = mapOf(
            "debtorAccountId" to ACCOUNT,
            "creditorIban" to "DE89 3704 0044 0532 0130 00",
            "amount" to "120.50",
            "currency" to "EUR",
        )
    }
}

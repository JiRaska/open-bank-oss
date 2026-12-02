// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.integration

import com.openbank.ledger.application.port.`in`.JournalLineRequest
import com.openbank.ledger.application.port.`in`.LedgerUseCase
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.domain.model.JournalSide
import com.openbank.ledger.domain.model.LedgerConflictException
import com.openbank.ledger.it.PostgresRedpandaTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.smallrye.mutiny.coroutines.asUni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Shipped default: `openbank.ledger.restriction.legal-enforcement-enabled` is OFF until
 * Balance-funded permit issuance exists. A LEGAL restriction is projected but blocks nothing, so
 * protected funds stay payable; a non-legal FULL block is still enforced.
 */
@QuarkusTest
@QuarkusTestResource(value = PostgresRedpandaTestResource::class, restrictToAnnotatedClass = true)
@TestSecurity(user = "service-account-openbank-legal-process", roles = ["ROLE_API"])
class LedgerRestrictionLegalEnforcementOffIT {
    @Inject
    lateinit var ledger: LedgerUseCase

    private val pocket = UUID.randomUUID()

    @Test
    fun `with legal enforcement off a legal restriction is projected and blocks nothing`() {
        val outcome = apply(
            "LEGAL",
            mapOf("type" to "FULL"),
            mapOf(
                "type" to "POCKET",
                "id" to pocket,
                "currency" to "CZK",
            ),
        )
        assertThat(outcome).isEqualTo("APPLY")
        assertThat(post()).isNotNull()
    }

    @Test
    fun `with legal enforcement off a non-legal full block is still enforced`() {
        apply("OPERATOR", mapOf("type" to "FULL"), mapOf("type" to "ACCOUNT", "id" to pocket))
        assertThatThrownBy { post() }.isInstanceOf(LedgerConflictException::class.java)
            .hasMessageContaining("blocked for debits")
    }

    private fun apply(source: String, amount: Map<String, Any?>, scope: Map<String, Any?>): String {
        val id = UUID.randomUUID()
        return given().contentType(ContentType.JSON).body(
            mapOf(
                "schemaVersion" to 1,
                "revision" to 1,
                "source" to source,
                "scope" to scope,
                "legalKind" to if (source == "LEGAL") "ENFORCEMENT" else null,
                "disposition" to "HOLD",
                "amount" to amount,
                "tippingOff" to "NONE",
                "contentSha256" to "a".repeat(64),
            ),
        ).put("/api/v1/ledger/restrictions/$id").then().statusCode(200).extract().jsonPath().getString("outcome")
    }

    private fun post(): UUID {
        val today = LocalDate.now()
        val amount = BigDecimal("20.00")
        val line = JournalLineRequest(
            glAccountId = UUID.fromString("a0000000-0000-0000-0000-000000000002"),
            side = JournalSide.DEBIT,
            amount = amount,
            currencyCode = "CZK",
            fxRate = null,
            baseAmount = amount,
            baseCurrencyCode = "CZK",
            subAccountId = pocket,
        )
        val command = PostJournalCommand(
            idempotencyKey = UUID.randomUUID().toString(),
            transactionId = UUID.randomUUID(),
            entryDate = today,
            valueDate = today,
            description = "Restriction flag-off fixture",
            lines = listOf(line, line.copy(side = JournalSide.CREDIT, subAccountId = UUID.randomUUID())),
            postedBy = UUID.randomUUID(),
        )
        return VertxContextSupport.subscribeAndAwait {
            CoroutineScope(Dispatchers.Unconfined).async { ledger.postJournal(command).id }.asUni()
        }
    }
}

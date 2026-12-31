// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.application.port.`in`.BalanceUseCase
import com.openbank.balance.application.port.`in`.ReleaseHoldCommand
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.LedgerPermitRevocation
import com.openbank.balance.application.port.out.LedgerProjectionPort
import com.openbank.balance.application.port.out.LegalOperator
import com.openbank.balance.application.port.out.VoidOutcome
import com.openbank.balance.application.usecase.LegalDebitCommand
import com.openbank.balance.application.usecase.LegalDebitOutcome
import com.openbank.balance.application.usecase.LegalDisbursementReleaseService
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.balance.domain.model.BalanceEventActors
import com.openbank.balance.it.RecordingLedgerPermitPort
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.asUni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import javax.sql.DataSource

/** Real PostgreSQL: neither hold TTL nor generic payment recovery may release legal protection. */
@QuarkusTest
@QuarkusTestResource(com.openbank.balance.it.PostgresRedpandaTestResource::class)
@TestSecurity(user = "service-account-openbank-legal-expiry-it", roles = ["ROLE_API"])
class LegalHoldExpiryIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var service: LegalFundsService

    @Inject
    lateinit var balances: BalanceUseCase

    @Inject
    lateinit var projection: LedgerProjectionPort

    @Inject
    lateinit var release: LegalDisbursementReleaseService

    @Inject
    lateinit var ledger: RecordingLedgerPermitPort

    @Test
    fun `legal holds survive TTL and payment recovery until booking or distinct maker checker release`() {
        val debtor = UUID.randomUUID()
        val account = UUID.randomUUID()
        val creditor = UUID.randomUUID()
        val proceedings = UUID.randomUUID()
        seed(account, "20000")
        await {
            service.applyProceedings(
                com.openbank.balance.application.port.out.ProceedingsSnapshot(
                    proceedingsId = proceedings,
                    revision = 1,
                    debtorPartyId = debtor,
                    currency = "CZK",
                    deliveredOn = LocalDate.parse("2026-03-01"),
                    claimAmount = BigDecimal("10000"),
                    claimDueOn = null,
                    legalForceNoticeOn = LocalDate.parse("2026-03-10"),
                    ended = false,
                    creditorAccountId = creditor,
                    accountIds = setOf(account),
                ),
            )
        }
        val withdrawal = UUID.randomUUID()
        val remittance = UUID.randomUUID()
        authorize(account, debtor, withdrawal, "100", null, null)
        authorize(account, debtor, remittance, "100", proceedings, creditor)
        assertThat(reserved(account)).isEqualByComparingTo("200")

        val holds = holds(account)
        assertThat(holds.mapValues { it.value.second })
            .containsExactlyInAnyOrderEntriesOf(
                mapOf(
                    withdrawal to LegalFundsService.HOLD_DEBTOR,
                    remittance to LegalFundsService.HOLD_REMITTANCE,
                ),
            )
        backdate(account)
        assertGenericRecoveryCannotRelease(account, withdrawal, remittance, holds)

        // A real booked projection remains the normal settlement path, even after the hold's TTL.
        await {
            projection.applyBookedDelta(
                journalEntryId = UUID.randomUUID(),
                accountId = account,
                currency = "CZK",
                delta = BigDecimal("-100"),
                transactionId = withdrawal,
                entryDate = LocalDate.now(),
                actorId = BalanceEventActors.LEDGER_PROJECTION,
            )
        }
        assertThat(releasedAt(withdrawal)).isNotNull()
        assertThat(releasedAt(remittance)).isNull()
        assertThat(reserved(account)).isEqualByComparingTo("100")

        // The only other release is the legal workflow's distinct human maker and checker.
        assertThat(await { release.request(remittance, LegalOperator("human-maker", "sub-human-maker")) })
            .isEqualTo(VoidOutcome.REQUESTED)
        ledger.revocations[remittance] = LedgerPermitRevocation.REVOKED
        assertThat(await { release.approve(remittance, LegalOperator("human-checker", "sub-human-checker")) })
            .isEqualTo(VoidOutcome.VOIDED)
        assertThat(releasedAt(remittance)).isNotNull()
        assertThat(reserved(account)).isEqualByComparingTo("0")
        assertThat(status(remittance)).isEqualTo(DisbursementStatus.VOID.name)
    }

    private fun assertGenericRecoveryCannotRelease(
        account: UUID,
        withdrawal: UUID,
        remittance: UUID,
        holds: Map<UUID, Pair<UUID, String>>,
    ) {
        val beforeRecovery = snapshot(account)
        assertThat(await { service.overdueUnbooked() }.map { it.transactionId })
            .contains(withdrawal, remittance)

        // This is the generic release used by payment recovery. It must not become a legal release.
        val recovery = holds.keys.map { tx ->
            tx to runCatching { await { balances.releaseHold(ReleaseHoldCommand(holds.getValue(tx).first)) } }
        }.toMap()
        assertThat(recovery.values).allSatisfy { result ->
            assertThat(result.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        }
        assertThat(snapshot(account)).isEqualTo(beforeRecovery)
    }

    private fun authorize(
        account: UUID,
        debtor: UUID,
        transaction: UUID,
        amount: String,
        proceedings: UUID?,
        creditor: UUID?,
    ) {
        val outcome = await {
            service.authorize(
                LegalDebitCommand(
                    accountId = account,
                    currency = "CZK",
                    amount = BigDecimal(amount),
                    transactionId = transaction,
                    actor = "service-account-openbank-legal-expiry-it",
                    proceedingsId = proceedings,
                    posting = mapOf(
                        "idempotencyKey" to transaction.toString(),
                        "transactionId" to transaction.toString(),
                        "entryDate" to "2026-12-09",
                        "valueDate" to "2026-12-09",
                        "createdBy" to debtor.toString(),
                        "lines" to listOf(leg("DEBIT", amount, account), leg("CREDIT", amount, creditor)),
                    ),
                ),
            )
        }
        assertThat(outcome).isInstanceOf(LegalDebitOutcome.Permitted::class.java)
    }

    private fun leg(side: String, amount: String, subAccount: UUID?) = mapOf(
        "glAccountId" to "a0000000-0000-0000-0000-000000000002",
        "side" to side,
        "amount" to BigDecimal(amount),
        "currencyCode" to "CZK",
        "baseAmount" to BigDecimal(amount),
        "baseCurrencyCode" to "CZK",
        "subAccountId" to subAccount?.toString(),
    )

    private fun seed(account: UUID, amount: String) = dataSource.connection.use { conn ->
        conn.prepareStatement(
            "INSERT INTO balances(id,account_id,currency,booked_amount,available_amount,reserved_amount) " +
                "VALUES (?, ?, 'CZK', ?, ?, 0)",
        ).use { ps ->
            ps.setLong(1, account.mostSignificantBits or Long.MIN_VALUE)
            ps.setObject(2, account)
            ps.setBigDecimal(3, BigDecimal(amount))
            ps.setBigDecimal(4, BigDecimal(amount))
            ps.executeUpdate()
        }
    }

    private fun holds(account: UUID): Map<UUID, Pair<UUID, String>> = dataSource.connection.use { conn ->
        conn.prepareStatement(
            "SELECT hold_id, reference_id, reason FROM balance_holds WHERE account_id = ?",
        ).use { ps ->
            ps.setObject(1, account)
            ps.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        put(
                            UUID.fromString(rs.getString("reference_id")),
                            rs.getObject("hold_id", UUID::class.java) to rs.getString("reason"),
                        )
                    }
                }
            }
        }
    }

    private fun backdate(account: UUID) = dataSource.connection.use { conn ->
        conn.createStatement().use { st ->
            st.execute("UPDATE balance_holds SET expires_at = now() - interval '1 day' WHERE account_id = '$account'")
            st.execute("ALTER TABLE balance_legal_disbursement DISABLE TRIGGER balance_legal_disbursement_guard")
            st.execute(
                "UPDATE balance_legal_disbursement SET permit_expires_at = now() - interval '1 day' " +
                    "WHERE account_id = '$account'",
            )
            st.execute("ALTER TABLE balance_legal_disbursement ENABLE TRIGGER balance_legal_disbursement_guard")
        }
    }

    private fun snapshot(account: UUID): List<String> = dataSource.connection.use { conn ->
        listOf("balances", "balance_holds", "balance_legal_disbursement").flatMap { table ->
            conn.createStatement().use { st ->
                st.executeQuery(
                    "SELECT row_to_json(t)::text FROM $table t WHERE account_id = '$account' ORDER BY 1",
                ).use { rs ->
                    buildList { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }
    }

    private fun releasedAt(transaction: UUID): java.sql.Timestamp? = dataSource.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT released_at FROM balance_holds WHERE reference_id = '$transaction'").use { rs ->
                check(rs.next())
                rs.getTimestamp(1)
            }
        }
    }

    private fun reserved(account: UUID): BigDecimal = dataSource.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT reserved_amount FROM balances WHERE account_id = '$account'").use { rs ->
                check(rs.next())
                rs.getBigDecimal(1)
            }
        }
    }

    private fun status(transaction: UUID): String = dataSource.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery(
                "SELECT status FROM balance_legal_disbursement WHERE transaction_id = '$transaction'",
            ).use { rs ->
                check(rs.next())
                rs.getString(1)
            }
        }
    }

    private fun <T> await(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }
}

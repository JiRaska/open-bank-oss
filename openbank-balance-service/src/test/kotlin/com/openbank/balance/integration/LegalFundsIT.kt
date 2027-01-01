// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.integration

import com.openbank.balance.application.port.out.LedgerPermitRevocation
import com.openbank.balance.application.port.out.LegalOperator
import com.openbank.balance.application.port.out.LegalReleaseRepository
import com.openbank.balance.application.port.out.VoidOutcome
import com.openbank.balance.application.usecase.LegalDisbursementReleaseService
import com.openbank.balance.application.usecase.LegalFundsService
import com.openbank.balance.it.RecordingLedgerPermitPort
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.quarkus.test.security.oidc.Claim
import io.quarkus.test.security.oidc.OidcSecurity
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
import org.hamcrest.Matchers.equalTo
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Real HTTP + PostgreSQL for protected funds (CZ o.s.r. ss.304b, 307, 309). The ledger is the
 * recording stand-in; what reaches it is asserted, because a permit IS the money leaving.
 */
@QuarkusTest
@QuarkusTestResource(com.openbank.balance.it.PostgresRedpandaTestResource::class)
@TestSecurity(user = "service-account-openbank-legal-it", roles = ["ROLE_API"])
class LegalFundsIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var ledger: RecordingLedgerPermitPort

    @Inject
    lateinit var service: LegalFundsService

    @Inject
    lateinit var release: LegalDisbursementReleaseService

    @Inject
    lateinit var releases: LegalReleaseRepository

    private val debtor = UUID.randomUUID()
    private val account = UUID.randomUUID()
    private val creditor = UUID.randomUUID()

    @AfterEach
    fun reset() {
        ledger.refuse = false
    }

    @Test
    fun `s309 same-day creditors split pro rata no matter who asks how often`() {
        seed(account, "14680") // 14 580 protected + 100 seizable
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        proceedings(first, listOf(account), claim = "100", notice = "2026-03-10")
        proceedings(second, listOf(account), claim = "100", notice = "2026-03-10")
        // The first creditor asks twenty times for 5: only its half of the 100 can ever leave.
        val granted = (1..20).count { debit(account, "5", proceedings = first).extract().statusCode() == 200 }
        assertThat(granted).isEqualTo(10)
        debit(account, "50", proceedings = second).statusCode(200)
        debit(account, "0.01", proceedings = second).statusCode(409)
    }

    @Test
    fun `a pocket already attached for another debtor refuses a second debtor's proceedings`() {
        seed(account, "1000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "100")
        val body =
            proceedingsBody(listOf(account), "100", null, 1, "2026-03-01") + ("debtorPartyId" to UUID.randomUUID())
        given().contentType(ContentType.JSON).body(body).put("/api/v1/balances/legal/proceedings/${UUID.randomUUID()}")
            .then().statusCode(409)
    }

    @Test
    fun `a debit whose hold the booking already released can never be released by operators`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
        val tx = UUID.randomUUID()
        request(account, "14580", tx, posting(tx, account, "14580", null)).statusCode(200)
        backdatePermit(tx)
        assertThat(await { release.request(tx, op("op-a")) }).isEqualTo(VoidOutcome.REQUESTED)
        // What the ledger projection does when the posting books: the hold is released.
        sql("UPDATE balance_holds SET released_at = now() WHERE reference_id = '$tx'")
        // Even a ledger that (wrongly) answered REVOKED cannot release a booked debit.
        ledger.revocations[tx] = LedgerPermitRevocation.REVOKED
        assertThat(await { release.approve(tx, op("op-b")) }).isEqualTo(VoidOutcome.NOT_ELIGIBLE)
        assertThat(status(tx)).isEqualTo("PERMITTED")
    }

    @Test
    fun `a provisional allowance is raised, never lowered, once a verified value exists`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000", delivered = "2026-10-01")
        // Simulate a pack correction for that date by marking the stored figure as below it.
        sql(
            "ALTER TABLE balance_protected_allowance DISABLE TRIGGER balance_protected_allowance_guard;" +
                "UPDATE balance_protected_allowance SET amount = 10000, parameter_date = '2026-03-01' " +
                "WHERE debtor_party_id = '$debtor';" +
                "ALTER TABLE balance_protected_allowance ENABLE TRIGGER balance_protected_allowance_guard",
        )
        assertThat(await { service.settleProvisional() }).isGreaterThanOrEqualTo(0)
        assertThat(
            count(
                "balance_protected_allowance WHERE debtor_party_id = '$debtor' AND NOT parameter_provisional AND amount = 14580",
            ),
        )
            .isEqualTo(1)
        // And never downwards: the storage refuses lowering a settled amount.
        val error = runCatching {
            sql("UPDATE balance_protected_allowance SET amount = 1 WHERE debtor_party_id = '$debtor'")
        }
            .exceptionOrNull()
        assertThat(error).isNotNull()
    }

    @Test
    fun `two debtors attaching one pocket concurrently - exactly one succeeds`() {
        seed(account, "1000")
        repeat(5) {
            val pocket = UUID.randomUUID()
            seed(pocket, "1000")
            val bodies = (1..2).map {
                proceedingsBody(listOf(pocket), "100", null, 1, "2026-03-01") + ("debtorPartyId" to UUID.randomUUID())
            }
            val start = java.util.concurrent.CountDownLatch(1)
            val statuses = java.util.concurrent.Executors.newFixedThreadPool(2).use { pool ->
                bodies.map { body ->
                    pool.submit<Int> {
                        start.await()
                        given().contentType(ContentType.JSON).body(body)
                            .put(
                                "/api/v1/balances/legal/proceedings/${UUID.randomUUID()}",
                            ).then().extract().statusCode()
                    }
                }.also { start.countDown() }.map { it.get() }
            }
            // The loser is a 409 (application check) or a 500 only if it reached the storage backstop.
            assertThat(statuses.count { it == 200 }).isEqualTo(1)
            assertThat(count("balance_legal_attached_account WHERE account_id = '$pocket'")).isEqualTo(1)
        }
    }

    @Test
    fun `the storage refuses a second active debtor on a pocket even without the application check`() {
        seed(account, "1000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "100")
        val other = UUID.randomUUID()
        val allowance = UUID.randomUUID()
        val p = UUID.randomUUID()
        val error = runCatching {
            sql(
                "INSERT INTO balance_protected_allowance (allowance_id, debtor_party_id, currency, amount, " +
                    "parameter_date) " +
                    "VALUES ('$allowance', '$other', 'CZK', 14580, '2026-03-01');" +
                    "INSERT INTO balance_legal_proceedings (proceedings_id, debtor_party_id, currency, delivered_on, " +
                    "claim_amount, allowance_id, revision) VALUES ('$p', '$other', 'CZK', '2026-03-01', 100, " +
                    "'$allowance', 1);" +
                    "INSERT INTO balance_legal_attached_account (proceedings_id, account_id, currency) " +
                    "VALUES ('$p', '$account', 'CZK')",
            )
        }.exceptionOrNull()
        assertThat(error).hasMessageContaining("attached for another debtor")
    }

    @Test
    fun `undeclared request fields are refused`() {
        given().contentType(ContentType.JSON).body(
            proceedingsBody(listOf(account), "100", null, 1, "2026-03-01") + ("reasonCode" to "X"),
        )
            .put("/api/v1/balances/legal/proceedings/${UUID.randomUUID()}").then().statusCode(400)
    }

    @Test
    fun `legal debit requires an idempotency key matching its transaction`() {
        val tx = UUID.randomUUID()
        val body = mapOf(
            "accountId" to account,
            "currency" to "CZK",
            "amount" to BigDecimal("1"),
            "transactionId" to tx,
            "posting" to posting(tx, account, "1", null),
        )
        given().contentType(ContentType.JSON).body(body)
            .post("/api/v1/balances/legal/debits").then().statusCode(400)
        given().contentType(ContentType.JSON).header("Idempotency-Key", UUID.randomUUID().toString()).body(body)
            .post("/api/v1/balances/legal/debits").then().statusCode(400)
    }

    @Test
    fun `a permitted debit that never booked is released only by two operators after the ledger confirms expiry`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
        val tx = UUID.randomUUID()
        request(account, "14580", tx, posting(tx, account, "14580", null)).statusCode(200)
        // The API identity of this class is not a supervisor.
        given().contentType(
            ContentType.JSON,
        ).post("/api/v1/balances/legal/disbursements/$tx/void-requests").then().statusCode(403)
        // Inside the permit window nothing can be requested.
        assertThat(await { release.request(tx, op("op-a")) }).isEqualTo(VoidOutcome.NOT_ELIGIBLE)
        backdatePermit(tx)
        assertThat(await { release.request(tx, op("op-a")) }).isEqualTo(VoidOutcome.REQUESTED)
        ledger.revocations[tx] = LedgerPermitRevocation.REVOKED
        assertThat(await { release.approve(tx, op("op-a")) }).isEqualTo(VoidOutcome.SAME_OPERATOR)
        for (answer in listOf(LedgerPermitRevocation.OPEN, LedgerPermitRevocation.BOOKED)) {
            ledger.revocations[tx] = answer
            assertThat(await { release.approve(tx, op("op-b")) }).isEqualTo(VoidOutcome.NOT_ELIGIBLE)
        }
        assertThat(status(tx)).isEqualTo("PERMITTED")
        assertThat(reserved(account)).isEqualByComparingTo("14580")
        ledger.revocations[tx] = LedgerPermitRevocation.REVOKED
        assertThat(await { release.approve(tx, op("op-b")) }).isEqualTo(VoidOutcome.VOIDED)
        assertThat(status(tx)).isEqualTo("VOID")
        assertThat(reserved(account)).isEqualByComparingTo("0")
        debit(account, "14580").statusCode(200)
    }

    /** A PERMITTED debit whose permit window ended and whose permit the ledger confirms revoked. */
    private fun releasable(): UUID {
        attach()
        return expiredPermit("14580")
    }

    private fun attach() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
    }

    private fun expiredPermit(amount: String): UUID {
        val tx = UUID.randomUUID()
        request(account, amount, tx, posting(tx, account, amount, null)).statusCode(200)
        backdatePermit(tx)
        ledger.revocations[tx] = LedgerPermitRevocation.REVOKED
        return tx
    }

    @Test
    fun `a release is refused to the same subject under a new username and to a former username`() {
        val tx = releasable()
        assertThat(await { release.request(tx, op("op-a")) }).isEqualTo(VoidOutcome.REQUESTED)
        for (same in listOf(op("op-renamed", "sub-op-a"), op("op-a", "sub-new-holder"), op("op-b", null))) {
            assertThat(await { release.approve(tx, same) }).describedAs("$same").isEqualTo(VoidOutcome.SAME_OPERATOR)
            // The repository refuses on its own too, under the row lock.
            assertThat(await { releases.approveVoid(tx, same, Instant.now()) }).describedAs("$same, repository")
                .isEqualTo(VoidOutcome.SAME_OPERATOR)
        }
        assertThat(status(tx)).isEqualTo("PERMITTED")
        // Refused before the ledger was asked: a revoked permit could not be taken back.
        assertThat(ledger.revokeRequests).doesNotContain(tx)
        // The database refuses one subject on both sides whatever the usernames are.
        assertThatThrownBy {
            sql(
                "UPDATE balance_legal_disbursement SET status = 'VOID', void_approved_by = 'op-renamed', " +
                    "void_approved_by_sub = 'sub-op-a' WHERE transaction_id = '$tx'",
            )
        }.hasMessageContaining("balance_legal_disbursement_two_operator_sub")
        // The requester's subject is frozen, also in the step that approves.
        assertThatThrownBy {
            sql(
                "UPDATE balance_legal_disbursement SET status = 'VOID', void_requested_by_sub = 'sub-op-x', " +
                    "void_approved_by = 'op-renamed', void_approved_by_sub = 'sub-op-a' WHERE transaction_id = '$tx'",
            )
        }.hasMessageContaining("only advances its status")
        assertThat(await { release.approve(tx, op("op-b")) }).isEqualTo(VoidOutcome.VOIDED)
        assertThat(column(tx, "void_requested_by_sub")).isEqualTo("sub-op-a")
        assertThat(column(tx, "void_approved_by_sub")).isEqualTo("sub-op-b")
    }

    @Test
    fun `a request stored without a subject is never approved and is made again`() {
        val tx = releasable()
        assertThat(await { release.request(tx, op("op-a", null)) }).isEqualTo(VoidOutcome.SAME_OPERATOR)
        assertThat(column(tx, "void_requested_by")).isNull()
        // What an older replica writes: the username alone.
        sql("UPDATE balance_legal_disbursement SET void_requested_by = 'op-a' WHERE transaction_id = '$tx'")

        assertThat(await { release.approve(tx, op("op-b")) }).isEqualTo(VoidOutcome.NOT_ELIGIBLE)
        assertThat(await { releases.approveVoid(tx, op("op-b"), Instant.now()) }).isEqualTo(VoidOutcome.NOT_ELIGIBLE)
        assertThat(status(tx)).isEqualTo("PERMITTED")
        assertThat(ledger.revokeRequests).doesNotContain(tx)

        assertThat(await { release.request(tx, op("op-c")) }).isEqualTo(VoidOutcome.REQUESTED)
        assertThat(column(tx, "void_superseded_requested_by")).isEqualTo("op-a")
        // An identified request is not replaced, in the application or in the database.
        assertThat(await { release.request(tx, op("op-d")) }).isEqualTo(VoidOutcome.NOT_ELIGIBLE)
        assertThatThrownBy {
            sql(
                "UPDATE balance_legal_disbursement SET void_requested_by_sub = 'sub-op-d', " +
                    "void_superseded_requested_by = void_requested_by " +
                    "WHERE transaction_id = '$tx'",
            )
        }.hasMessageContaining("only advances its status")
        assertThat(await { release.approve(tx, op("op-c")) }).isEqualTo(VoidOutcome.SAME_OPERATOR)
        // Who asked first stays excluded: before the ledger, under the row lock and in the database.
        assertThat(await { release.approve(tx, op("op-a")) }).isEqualTo(VoidOutcome.SAME_OPERATOR)
        assertThat(await { releases.approveVoid(tx, op("op-a"), Instant.now()) }).isEqualTo(VoidOutcome.SAME_OPERATOR)
        assertThat(ledger.revokeRequests).doesNotContain(tx)
        assertThatThrownBy {
            sql(
                "UPDATE balance_legal_disbursement SET status = 'VOID', void_approved_by = 'op-a' " +
                    "WHERE transaction_id = '$tx'",
            )
        }.hasMessageContaining("superseded_requester")
        assertThat(await { release.approve(tx, op("op-b")) }).isEqualTo(VoidOutcome.VOIDED)
    }

    @Test
    fun `debtor debit within the protected amount is permitted, above it refused with no permit`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
        val first = debit(account, "14000").statusCode(200).extract().jsonPath()
        assertThat(BigDecimal(first.getString("fromAllowance"))).isEqualByComparingTo("14000")
        assertThat(ledger.issued.filter { it.accountId == account }).singleElement().satisfies({
            assertThat(it.amount).isEqualByComparingTo("14000")
            assertThat(it.accountRevision).isEqualTo(RecordingLedgerPermitPort.REVISION)
        })
        // 580 of the allowance is left and nothing above the claim is free.
        debit(account, "581").statusCode(409)
        debit(account, "580").statusCode(200)
        assertThat(ledger.issued.count { it.accountId == account }).isEqualTo(2)
    }

    @Test
    fun `remittance waits for legal force, takes only its share and never the protected amount`() {
        seed(account, "20000")
        val p = UUID.randomUUID()
        proceedings(p, listOf(account), claim = "10000", notice = null)
        debit(account, "100", proceedings = p).statusCode(409)
        proceedings(p, listOf(account), claim = "10000", notice = "2026-03-10", revision = 2)
        // 20 000 - 14 580 protected = 5 420 seizable.
        debit(account, "5421", proceedings = p).statusCode(409)
        debit(account, "5420", proceedings = p).statusCode(200)
        // The protected amount is still fully payable to the debtor.
        debit(account, "14580").statusCode(200)
    }

    @Test
    fun `a remittance crediting anything but the recorded creditor account is refused`() {
        seed(account, "20000")
        val p = UUID.randomUUID()
        proceedings(p, listOf(account), claim = "10000", notice = "2026-03-10")
        debit(account, "100", proceedings = p, credit = UUID.randomUUID()).statusCode(409)
        debit(account, "100", proceedings = p, credit = null).statusCode(409)
        assertThat(ledger.issued.none { it.accountId == account }).isTrue()
    }

    @Test
    fun `a posting that does not debit exactly the amount from the pocket is a 400`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
        val tx = UUID.randomUUID()
        request(account, "100", tx, posting(tx, account, "99", null)).statusCode(400)
        request(account, "100", tx, posting(UUID.randomUUID(), account, "100", null)).statusCode(400)
        val other = UUID.randomUUID()
        val twoDebits = posting(tx, account, "100", null).let { p ->
            @Suppress("UNCHECKED_CAST")
            p + ("lines" to (p["lines"] as List<Any>) + listOf(leg("DEBIT", "1", other), leg("CREDIT", "1", null)))
        }
        request(account, "100", tx, twoDebits).statusCode(400)
    }

    @Test
    fun `a replayed transactionId with any other fact is refused and builds no permit`() {
        val second = UUID.randomUUID()
        seed(account, "20000")
        seed(second, "1")
        proceedings(UUID.randomUUID(), listOf(account, second), claim = "10000")
        val tx = UUID.randomUUID()
        request(account, "100", tx, posting(tx, account, "100", null)).statusCode(200)
        request(account, "100", tx, posting(tx, account, "100", null)).statusCode(200) // identical replay
        request(account, "100", tx, posting(tx, account, "100", UUID.randomUUID())).statusCode(409)
        request(second, "100", tx, posting(tx, second, "100", null)).statusCode(409)
        assertThat(
            ledger.issued.filter {
                it.transactionId == tx
            },
        ).allSatisfy({ assertThat(it.accountId).isEqualTo(account) })
    }

    @Test
    fun `a ledger refusal releases the hold and the protected amount counts again`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
        ledger.refuse = true
        debit(account, "14580").statusCode(409)
        assertThat(reserved(account)).isEqualByComparingTo("0")
        ledger.refuse = false
        debit(account, "14580").statusCode(200)
        assertThat(reserved(account)).isEqualByComparingTo("14580")
    }

    @Test
    fun `an unbooked permit past its window is reported and stays held, fail closed`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
        debit(account, "14580").statusCode(200)
        assertThat(await { service.overdueUnbooked() }.none { it.accountId == account }).isTrue()
        sql(
            "ALTER TABLE balance_legal_disbursement DISABLE TRIGGER balance_legal_disbursement_guard;" +
                "UPDATE balance_legal_disbursement SET permit_expires_at = now() - interval '1 day' " +
                "WHERE account_id = '$account';" +
                "ALTER TABLE balance_legal_disbursement ENABLE TRIGGER balance_legal_disbursement_guard",
        )
        assertThat(await { service.overdueUnbooked() }.filter { it.accountId == account }).hasSize(1)
        // Nothing was released: the protected amount is still consumed and the funds still held.
        assertThat(reserved(account)).isEqualByComparingTo("14580")
        debit(account, "1").statusCode(409)
    }

    @Test
    fun `a ledger refusal on a replay of a permitted debit never releases it`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000")
        val tx = UUID.randomUUID()
        request(account, "14580", tx, posting(tx, account, "14580", null)).statusCode(200)
        ledger.refuse = true
        request(account, "14580", tx, posting(tx, account, "14580", null)).statusCode(409)
        ledger.refuse = false
        assertThat(reserved(account)).isEqualByComparingTo("14580")
        debit(account, "1").statusCode(409)
        assertThat(status(tx)).isEqualTo("PERMITTED")
    }

    @Test
    fun `overlapping proceedings share one allowance paid from the highest-balance account`() {
        val low = UUID.randomUUID()
        seed(account, "20000")
        seed(low, "15000")
        proceedings(UUID.randomUUID(), listOf(low, account), claim = "1000")
        proceedings(UUID.randomUUID(), listOf(low), claim = "1000", delivered = "2026-04-01")
        assertThat(count("balance_protected_allowance WHERE debtor_party_id = '$debtor'")).isEqualTo(1)
        // The allowance lives on the higher account; the lower one keeps only its unattached excess.
        debit(low, "14000").statusCode(409)
        debit(account, "14580").statusCode(200)
    }

    @Test
    fun `an order delivered after the last verified period keeps protection, flagged provisional`() {
        seed(account, "20000")
        proceedings(UUID.randomUUID(), listOf(account), claim = "10000", delivered = "2026-10-01")
        assertThat(
            count(
                "balance_protected_allowance WHERE debtor_party_id = '$debtor' AND parameter_provisional AND amount " +
                    "= 14580",
            ),
        )
            .isEqualTo(1)
        debit(account, "14580").statusCode(200)
    }

    // --- fixtures ---------------------------------------------------------------------------------

    private fun proceedings(
        id: UUID,
        accounts: List<UUID>,
        claim: String,
        notice: String? = null,
        revision: Long = 1,
        delivered: String = "2026-03-01",
    ) {
        given().contentType(ContentType.JSON).body(proceedingsBody(accounts, claim, notice, revision, delivered))
            .put("/api/v1/balances/legal/proceedings/$id").then().statusCode(200)
    }

    private fun proceedingsBody(
        accounts: List<UUID>,
        claim: String,
        notice: String?,
        revision: Long,
        delivered: String,
    ) = mapOf(
        "revision" to revision,
        "debtorPartyId" to debtor,
        "currency" to "CZK",
        "deliveredOn" to delivered,
        "claimAmount" to BigDecimal(claim),
        "legalForceNoticeOn" to notice,
        "accountIds" to accounts,
        "creditorAccountId" to creditor,
    )

    private fun debit(
        from: UUID,
        amount: String,
        proceedings: UUID? = null,
        credit: UUID? = if (proceedings !=
            null
        ) {
            creditor
        } else {
            null
        },
    ) = UUID.randomUUID().let { tx -> request(from, amount, tx, posting(tx, from, amount, credit), proceedings) }

    private fun request(from: UUID, amount: String, tx: UUID, posting: Map<String, Any?>, proceedings: UUID? = null) =
        given().contentType(ContentType.JSON).header("Idempotency-Key", tx.toString()).body(
            mapOf(
                "accountId" to from,
                "currency" to "CZK",
                "amount" to BigDecimal(amount),
                "transactionId" to tx,
                "proceedingsId" to proceedings,
                "posting" to posting,
            ),
        ).post("/api/v1/balances/legal/debits").then()

    private fun posting(tx: UUID, from: UUID, amount: String, credit: UUID?) = mapOf(
        "idempotencyKey" to tx.toString(),
        "transactionId" to tx.toString(),
        "entryDate" to "2026-12-03",
        "valueDate" to "2026-12-03",
        "createdBy" to debtor.toString(),
        "lines" to listOf(leg("DEBIT", amount, from), leg("CREDIT", amount, credit)),
    )

    private fun leg(side: String, amount: String, sub: UUID?) = mapOf(
        "glAccountId" to "a0000000-0000-0000-0000-000000000002",
        "side" to side,
        "amount" to BigDecimal(amount),
        "currencyCode" to "CZK",
        "baseAmount" to BigDecimal(amount),
        "baseCurrencyCode" to "CZK",
        "subAccountId" to sub?.toString(),
    )

    private fun seed(id: UUID, amount: String) = dataSource.connection.use { conn ->
        conn.prepareStatement(
            "INSERT INTO balances(id,account_id,currency,booked_amount,available_amount,reserved_amount) " +
                "VALUES (?, ?, 'CZK', ?, ?, 0)",
        ).use { ps ->
            ps.setLong(1, id.mostSignificantBits or Long.MIN_VALUE)
            ps.setObject(2, id)
            ps.setBigDecimal(3, BigDecimal(amount))
            ps.setBigDecimal(4, BigDecimal(amount))
            ps.executeUpdate()
        }
    }

    private fun reserved(id: UUID): BigDecimal = dataSource.connection.use { conn ->
        conn.prepareStatement("SELECT reserved_amount FROM balances WHERE account_id = ?").use { ps ->
            ps.setObject(1, id)
            ps.executeQuery().use { rs ->
                check(rs.next())
                rs.getBigDecimal(1)
            }
        }
    }

    private fun backdatePermit(tx: UUID) = sql(
        "ALTER TABLE balance_legal_disbursement DISABLE TRIGGER balance_legal_disbursement_guard;" +
            "UPDATE balance_legal_disbursement SET permit_expires_at = now() - interval '1 hour' WHERE " +
            "transaction_id = '$tx';" +
            "ALTER TABLE balance_legal_disbursement ENABLE TRIGGER balance_legal_disbursement_guard",
    )

    @Test
    @TestSecurity(user = "op-renamed", roles = ["ROLE_API", "ROLE_LEGAL_SUPERVISOR", "ROLE_LEGAL_APPROVER"])
    @OidcSecurity(
        claims = [Claim(key = "sub", value = "sub-op-a"), Claim(key = "preferred_username", value = "op-renamed")],
    )
    fun `the endpoints compare the subject of the verified token`() {
        attach()
        val tx = expiredPermit("4000")
        void(tx, "void-requests").statusCode(200)
        assertThat(column(tx, "void_requested_by")).isEqualTo("op-renamed")
        assertThat(column(tx, "void_requested_by_sub")).isEqualTo("sub-op-a")

        val other = expiredPermit("4000")
        assertThat(await { release.request(other, op("op-a")) }).isEqualTo(VoidOutcome.REQUESTED)
        void(other, "void-approvals").statusCode(403).body("outcome", equalTo("SAME_OPERATOR"))
        assertThat(status(other)).isEqualTo("PERMITTED")

        val foreign = expiredPermit("4000")
        assertThat(await { release.request(foreign, op("op-b")) }).isEqualTo(VoidOutcome.REQUESTED)
        void(foreign, "void-approvals").statusCode(200)
        assertThat(column(foreign, "void_approved_by_sub")).isEqualTo("sub-op-a")
    }

    @Test
    @TestSecurity(user = "op-a", roles = ["ROLE_API", "ROLE_LEGAL_SUPERVISOR", "ROLE_LEGAL_APPROVER"])
    fun `a token without a subject neither requests nor approves over HTTP`() {
        attach()
        val tx = expiredPermit("4000")
        void(tx, "void-requests").statusCode(403)
        assertThat(await { release.request(tx, op("op-b")) }).isEqualTo(VoidOutcome.REQUESTED)
        void(tx, "void-approvals").statusCode(403)
        assertThat(status(tx)).isEqualTo("PERMITTED")
    }

    private fun void(tx: UUID, step: String) =
        given().contentType(ContentType.JSON).header("Idempotency-Key", tx.toString())
            .post("/api/v1/balances/legal/disbursements/$tx/$step").then()

    private fun column(tx: UUID, name: String): String? = dataSource.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT $name FROM balance_legal_disbursement WHERE transaction_id = '$tx'").use {
                it.next()
                it.getString(1)
            }
        }
    }

    private fun op(username: String, subject: String? = "sub-$username") = LegalOperator(username, subject)

    private fun status(tx: UUID): String = dataSource.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT status FROM balance_legal_disbursement WHERE transaction_id = '$tx'").use { rs ->
                rs.next()
                rs.getString(1)
            }
        }
    }

    private fun count(from: String): Long = dataSource.connection.use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM $from").use { rs ->
                rs.next()
                rs.getLong(1)
            }
        }
    }

    private fun sql(statements: String) = dataSource.connection.use { conn ->
        statements.split(";").forEach { stmt -> conn.createStatement().use { it.execute(stmt) } }
    }

    private fun <T> await(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        CoroutineScope(Dispatchers.Unconfined).async { block() }.asUni()
    }
}

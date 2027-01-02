// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import com.openbank.clients.account.AccountClient
import com.openbank.interest.application.port.out.AccountDirectoryPort
import com.openbank.interest.application.port.out.AccountPage
import com.openbank.interest.application.port.out.AccountSnapshot
import com.openbank.interest.application.port.out.BalanceSnapshot
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.util.UUID

/**
 * [AccountDirectoryPort] adapter over [AccountServiceClient]. A balance failure degrades to null
 * (counted per account as unavailable by the accrual run); a listing failure is PROPAGATED, because
 * an empty or truncated account list is otherwise indistinguishable from "nothing to accrue".
 *
 * The generated client returns raw JAX-RS Responses; every call goes through the `AccountClient`
 * facade, the one place that classifies account-service's answers (ADR-0319).
 */
@ApplicationScoped
class AccountDirectoryAdapter : AccountDirectoryPort {

    @Inject
    @RestClient
    lateinit var client: AccountServiceClient

    private val accounts: AccountClient by lazy { AccountClient(client) }

    private val log = Logger.getLogger(AccountDirectoryAdapter::class.java)

    override fun listActiveAccounts(cursor: String?, limit: Int): Uni<AccountPage> =
        accounts.listActiveAccounts(limit, cursor).resumeOnCallerContext().map { page ->
            AccountPage(
                // `data` absent entirely binds as no rows, exactly like the hand-written DTO's
                // empty-list default did; a row that IS present but misses a field the accrual
                // formula needs is a truncated page, not a partial answer — the contract test
                // pins every one of these keys non-null.
                items = page.data.orEmpty().map { row ->
                    AccountSnapshot(
                        id = row.id ?: missingField("id"),
                        productId = row.productId ?: missingField("productId"),
                        accountType = row.accountType ?: missingField("accountType"),
                        currency = row.currencyCode ?: missingField("currencyCode"),
                    )
                },
                nextCursor = page.pagination?.nextCursor?.takeIf { page.pagination?.hasNextPage == true },
            )
        }
            // NOT fail-open: an empty page is only a valid answer to a SUCCESSFUL call. Swallowing
            // the error here shortened the account list silently, and a run over a truncated list
            // (or an empty one) is indistinguishable from a run with nothing to do - it was
            // reported as RAN. The caller turns the failure into an "unavailable" outcome.
            .onFailure().invoke { e ->
                log.warnf("account-service /active unavailable (cursor=%s): %s", cursor, e.message)
            }

    override fun bookedBalance(accountId: UUID): Uni<BalanceSnapshot?> = accounts.getAccountBalance(accountId)
        .resumeOnCallerContext()
        .map { balance ->
            val booked = balance.currentBalance
            if (booked == null) null else BalanceSnapshot(booked, balance.currencyCode ?: "CZK")
        }
        .onFailure().recoverWithItem { e ->
            log.warnf("account-service balance unavailable for %s; skipping its accrual: %s", accountId, e.message)
            null
        }

    private fun missingField(field: String): Nothing =
        error("account-service /active row carries no '$field' - the page is not a usable accrual input")
}

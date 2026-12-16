// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.client

import com.openbank.clients.account.AccountClient
import com.openbank.document.application.port.out.AccountInfo
import com.openbank.document.application.port.out.AccountLookupPort
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.util.UUID

/**
 * **Fail-open** [AccountLookupPort] adapter (mirrors [ProductCatalogAdapter]'s stance): an
 * unreachable account-service must never block signing — the caller degrades to a template
 * render without the IBAN/product clause rather than failing the ceremony.
 *
 * The generated client returns raw JAX-RS Responses; every call goes through the [AccountClient]
 * facade, the one place that classifies account-service's answers (ADR-0319, #13169). The
 * generated row type binds every field nullable, so a CURRENT row that arrives without a
 * `accountNumber`/`productId` degrades to "no account clause" exactly like any account-service
 * failure did before the migration; a `productId` that is not a UUID still throws inside the
 * catch below, same as with the hand-written DTO.
 */
@ApplicationScoped
class AccountAdapter : AccountLookupPort {

    @Inject
    @RestClient
    lateinit var client: AccountServiceClient

    private val accounts: AccountClient by lazy { AccountClient(client) }

    private val log = Logger.getLogger(AccountAdapter::class.java)

    // CURRENT, not just "first returned": the framework agreement's Article 2 names THE payment
    // account, and SAVINGS is opened alongside CURRENT for every retail onboarding (#1477 chain)
    // but is not what "the Customer is provided with a payment account" refers to.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun findCurrentAccount(partyId: UUID): AccountInfo? = try {
        val current = accounts.listAccounts(partyId).awaitSuspending().data.orEmpty()
            .firstOrNull { it.accountType == "CURRENT" }
        val iban = current?.accountNumber
        val productId = current?.productId
        if (iban != null && productId != null) {
            AccountInfo(iban = iban, productId = UUID.fromString(productId))
        } else {
            null
        }
    } catch (e: Exception) {
        log.warnf(
            "account-service unavailable for party %s; contract will omit account details: %s",
            partyId,
            e.message,
        )
        null
    }
}

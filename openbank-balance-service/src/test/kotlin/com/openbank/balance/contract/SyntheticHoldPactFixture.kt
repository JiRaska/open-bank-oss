// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.contract

import com.openbank.balance.domain.model.Balance
import com.openbank.balance.domain.model.BalanceHold
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import io.quarkus.test.junit.QuarkusTestProfile
import org.eclipse.microprofile.jwt.JsonWebToken
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** Shared by the checked-in folder replay and the publishable broker replay. */
object SyntheticHoldPactFixture {
    const val OUTBOUND_STATE = "synthetic outbound cover is available"
    const val RETURN_STATE = "synthetic return cover is available"
    const val RELEASE_STATE = "synthetic payment cover exists"
    private const val OUTBOUND_ACCOUNT = "94444444-5555-4666-8777-888888888888"
    private const val RETURN_ACCOUNT = "94444444-5555-4666-8777-888888888889"
    private const val RELEASE_HOLD = "94444444-5555-4666-8777-88888888888a"
    private const val RELEASE_REFERENCE = "94444444-5555-4666-8777-88888888888c"
    private const val TRANSACTION_CLIENT = "openbank-transaction"
    private const val PRINCIPAL = "service-account-openbank-transaction"

    val outbound: UUID = UUID.fromString(OUTBOUND_ACCOUNT)
    val returnSource: UUID = UUID.fromString(RETURN_ACCOUNT)
    val states = setOf(OUTBOUND_STATE, RETURN_STATE, RELEASE_STATE)

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "openbank.balance.synthetic-holds.enabled" to "true",
            "openbank.balance.synthetic-holds.source-account-id" to OUTBOUND_ACCOUNT,
            "openbank.balance.synthetic-holds.return-account-id" to RETURN_ACCOUNT,
        )
    }

    fun coverBalance(accountId: UUID, reserved: Boolean = false): Balance {
        val amount = BigDecimal("1000.00")
        val reservedAmount = if (reserved) BigDecimal("0.01") else BigDecimal.ZERO
        return Balance(
            id = UUID.randomUUID(),
            accountId = accountId,
            currency = "CZK",
            bookedAmount = amount,
            availableAmount = amount - reservedAmount,
            reservedAmount = reservedAmount,
            pendingAmount = BigDecimal.ZERO,
            updatedAt = OffsetDateTime.now(),
            version = 0L,
        )
    }

    fun releaseHold(): BalanceHold = BalanceHold(
        id = UUID.fromString(RELEASE_HOLD),
        accountId = returnSource,
        amount = BigDecimal("0.01"),
        currency = "CZK",
        reason = "payment $RELEASE_REFERENCE",
        referenceId = RELEASE_REFERENCE,
        expiresAt = null,
        createdAt = OffsetDateTime.now(),
        releasedAt = null,
        synthetic = true,
    )

    fun transactionIdentity(): QuarkusSecurityIdentity {
        val claims = mapOf(
            "azp" to TRANSACTION_CLIENT,
            "preferred_username" to PRINCIPAL,
            "sub" to "synthetic-cover-pact-transaction",
        )
        val jwt = object : JsonWebToken {
            override fun getName(): String = PRINCIPAL
            override fun getClaimNames(): Set<String> = claims.keys

            @Suppress("UNCHECKED_CAST")
            override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
        }
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
    }
}

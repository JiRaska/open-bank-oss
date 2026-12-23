// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.rest

import com.openbank.balance.application.usecase.AccountNotCreditableException
import com.openbank.balance.application.usecase.AccountStandingUnavailableException
import com.openbank.balance.application.usecase.BalanceNotFoundException
import com.openbank.balance.application.usecase.HoldNotFoundException
import com.openbank.balance.application.usecase.InsufficientFundsException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider

@Provider
class BalanceNotFoundMapper : ExceptionMapper<BalanceNotFoundException> {
    override fun toResponse(e: BalanceNotFoundException): Response =
        // `code` is a STABLE machine-readable discriminator (#17802): statement-service reads exactly
        // this value as "the pocket has no balance row yet" and closes it at zero. A 404 from anywhere
        // else (unknown route, ownership mismatch) carries no such code and stays a failure there.
        Response.status(404).entity(
            mapOf("error" to "NOT_FOUND", "code" to BALANCE_ROW_ABSENT, "message" to e.message),
        ).build()

    companion object {
        const val BALANCE_ROW_ABSENT = "BALANCE_ROW_ABSENT"
    }
}

@Provider
class InsufficientFundsMapper : ExceptionMapper<InsufficientFundsException> {
    override fun toResponse(e: InsufficientFundsException): Response =
        Response.status(422).entity(mapOf("error" to "INSUFFICIENT_FUNDS", "message" to e.message)).build()
}

@Provider
class HoldNotFoundMapper : ExceptionMapper<HoldNotFoundException> {
    override fun toResponse(e: HoldNotFoundException): Response =
        Response.status(404).entity(mapOf("error" to "NOT_FOUND", "message" to e.message)).build()
}

@Provider
class AccountNotCreditableMapper : ExceptionMapper<AccountNotCreditableException> {
    override fun toResponse(e: AccountNotCreditableException): Response = Response.status(HTTP_UNPROCESSABLE).entity(
        mapOf("error" to "ACCOUNT_NOT_CREDITABLE", "code" to ACCOUNT_NOT_CREDITABLE, "message" to e.message),
    ).build()

    companion object {
        const val ACCOUNT_NOT_CREDITABLE = "ACCOUNT_NOT_CREDITABLE"
        private const val HTTP_UNPROCESSABLE = 422
    }
}

@Provider
class AccountStandingUnavailableMapper : ExceptionMapper<AccountStandingUnavailableException> {
    override fun toResponse(e: AccountStandingUnavailableException): Response =
        Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(
            mapOf("error" to "UNAVAILABLE", "code" to "ACCOUNT_STANDING_UNAVAILABLE", "message" to e.message),
        ).build()
}

// SelfApprovalNotAllowedMapper / InvalidApprovalStateMapper (403/409) moved to
// openbank-libs-runtime's CommonExceptionMappers (issue #1394) — a service-local copy of the
// same exact type would collide non-deterministically with the shared one (issue #526).

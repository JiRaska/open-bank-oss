// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.infrastructure.rest

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.openbank.lending.domain.model.Loan
import com.openbank.libs.domain.money.Money

/**
 * One row of `GET /loans?partyId=`: the loan's own fields, flat as before, plus what is still owed.
 * An unknown amount is written as an explicit null, so a reader can tell it from a field it misspelled.
 */
data class PartyLoanResponse(
    @get:JsonUnwrapped val loan: Loan,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val outstandingPrincipal: Money?,
)

// SPDX-License-Identifier: Apache-2.0
package com.openbank.incentive.domain

import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.NotFound

class IncentiveNotFound(message: String) :
    NotFound(
        clientMessage = message,
        errorCode = IncentiveErrorCode.INCENTIVE_NOT_FOUND,
        legacyError = message,
    )

class IncentiveConflict(message: String) :
    Conflict(
        clientMessage = message,
        errorCode = IncentiveErrorCode.INCENTIVE_CONFLICT,
        legacyError = message,
    )

class IncentiveValidation(message: String) : RuntimeException(message)
